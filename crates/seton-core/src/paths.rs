use std::path::{Path, PathBuf};

use crate::error::{CoreError, CoreResult};

pub const APP_IDENTIFIER: &str = "com.seton.thoughtinbox";
pub const DATA_DIR_ENV_VAR: &str = "SETON_DATA_DIR";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AppPaths {
    pub data_dir: PathBuf,
    pub db_path: PathBuf,
    pub images_dir: PathBuf,
}

impl AppPaths {
    pub fn from_root(root: &Path) -> Self {
        Self {
            data_dir: root.to_path_buf(),
            db_path: root.join("seton.sqlite"),
            images_dir: root.join("capture-contexts").join("images"),
        }
    }

    /// Resolves the platform app data directory matching Tauri's `app_data_dir()`
    /// for `com.seton.thoughtinbox`, with an optional `SETON_DATA_DIR` override.
    ///
    /// On Android, no desktop data directory exists; callers should pass the
    /// app-private `filesDir` explicitly via [`AppPaths::from_root`] (or set
    /// `SETON_DATA_DIR`).
    pub fn resolve_default() -> CoreResult<Self> {
        Self::resolve_default_with_override(std::env::var(DATA_DIR_ENV_VAR).ok().as_deref())
    }

    fn resolve_default_with_override(override_dir: Option<&str>) -> CoreResult<Self> {
        if let Some(trimmed) = override_dir.map(str::trim).filter(|s| !s.is_empty()) {
            return Ok(Self::from_root(Path::new(trimmed)));
        }

        Self::resolve_platform_default()
    }

    #[cfg(not(target_os = "android"))]
    fn resolve_platform_default() -> CoreResult<Self> {
        let base = dirs::data_dir().ok_or_else(|| {
            CoreError::Runtime("could not resolve platform application data directory".into())
        })?;
        Ok(Self::from_root(&base.join(APP_IDENTIFIER)))
    }

    #[cfg(target_os = "android")]
    fn resolve_platform_default() -> CoreResult<Self> {
        Err(CoreError::Runtime(format!(
            "Android requires an explicit app-private data directory via AppPaths::from_root(...) or {DATA_DIR_ENV_VAR}"
        )))
    }

    pub fn ensure_dirs(&self) -> CoreResult<()> {
        if let Some(parent) = self.db_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        std::fs::create_dir_all(&self.images_dir)?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use tempfile::TempDir;

    use super::*;

    #[test]
    fn builds_db_and_images_paths_under_root() {
        let root = PathBuf::from("/tmp/seton-test");
        let paths = AppPaths::from_root(&root);

        assert_eq!(paths.data_dir, root);
        assert!(paths.db_path.ends_with("seton.sqlite"));
        assert!(paths.images_dir.ends_with("capture-contexts/images"));
    }

    #[test]
    fn resolve_default_uses_trimmed_env_override() {
        let paths = AppPaths::resolve_default_with_override(Some("  /data/user/0/app/files  "))
            .expect("override should resolve");

        assert_eq!(paths.data_dir, PathBuf::from("/data/user/0/app/files"));
        assert_eq!(
            paths.db_path,
            PathBuf::from("/data/user/0/app/files/seton.sqlite")
        );
        assert_eq!(
            paths.images_dir,
            PathBuf::from("/data/user/0/app/files/capture-contexts/images")
        );
    }

    #[test]
    fn ensure_dirs_creates_data_and_images_directories() {
        let temp = TempDir::new().unwrap();
        let root = temp.path().join("app-files");
        let paths = AppPaths::from_root(&root);

        paths.ensure_dirs().expect("ensure_dirs should succeed");

        assert!(paths.data_dir.is_dir());
        assert!(paths.images_dir.is_dir());
    }
}
