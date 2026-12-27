//! Seton's design tokens: a cool mineral palette with one petrol accent, and a
//! sync step that pushes it into `gpui-component`'s own theme.
//!
//! Type has two voices: the serif is the writer's words, the sans is the app.
//! Mono is only for code, TeX and file paths.
//!
//! Colour rules: `accent` marks the caret, selection, focus and switched-on
//! controls, nothing decorative. `faint` is below 4.5:1, so it is never used
//! for text someone needs to read. `rule` outlines inputs; `hairline` divides.

use gpui::{App, Global, Hsla, Pixels, SharedString, Window, WindowAppearance, px, rgb, rgba};
use gpui_component::Theme;

#[derive(Clone, Debug)]
pub struct SetonTheme {
    // Surfaces
    pub bg: Hsla,
    pub sidebar: Hsla,
    pub raised: Hsla,
    pub hover: Hsla,
    pub scrim: Hsla,

    // Ink
    pub fg: Hsla,
    pub ink_soft: Hsla,
    pub muted: Hsla,
    pub faint: Hsla,

    // Lines
    pub hairline: Hsla,
    pub rule: Hsla,

    // Accents
    pub accent: Hsla,
    pub accent_soft: Hsla,
    pub accent_fg: Hsla,
    pub mark: Hsla,
    pub mark_fg: Hsla,
    pub selection: Hsla,
    pub danger: Hsla,
    /// Low-alpha danger wash for armed (about-to-delete) states.
    pub danger_soft: Hsla,
    pub ok: Hsla,

    // Type
    pub prose_font: SharedString,
    pub ui_font: SharedString,
    pub mono_font: SharedString,
    pub prose_size: Pixels,
    pub ui_size: Pixels,
    pub small_size: Pixels,
    pub meta_size: Pixels,

    // Shape
    pub radius: Pixels,
    pub radius_sm: Pixels,
    pub measure: Pixels,
    pub sidebar_width: Pixels,
}

impl Global for SetonTheme {}

const PROSE_FONTS: &[&str] = &[
    "Literata",
    "Source Serif 4",
    "Iowan Old Style",
    "Charter",
    "Source Serif Pro",
    "C059",
    "Georgia",
    "Noto Serif",
    "DejaVu Serif",
];

const UI_FONTS: &[&str] = &[
    "Atkinson Hyperlegible Next",
    "Atkinson Hyperlegible",
    "SF Pro Text",
    "Segoe UI Variable Text",
    "Segoe UI",
    "Adwaita Sans",
    "Cantarell",
    "Noto Sans",
    "DejaVu Sans",
];

const MONO_FONTS: &[&str] = &[
    "Atkinson Hyperlegible Mono",
    "IBM Plex Mono",
    "SF Mono",
    "Menlo",
    "Cascadia Mono",
    "Consolas",
    "DejaVu Sans Mono",
];

fn pick_font(available: &[String], preferred: &[&'static str], fallback: &str) -> SharedString {
    preferred
        .iter()
        .find(|name| available.iter().any(|a| a == *name))
        .map(|name| SharedString::from(*name))
        .unwrap_or_else(|| SharedString::from(fallback.to_string()))
}

fn hex(value: u32) -> Hsla {
    rgb(value).into()
}

fn hexa(value: u32) -> Hsla {
    rgba(value).into()
}

impl SetonTheme {
    fn palette(dark: bool, prose: SharedString, ui: SharedString, mono: SharedString) -> Self {
        if dark {
            Self {
                bg: hex(0x151817),
                sidebar: hex(0x101312),
                raised: hex(0x1e2220),
                hover: hexa(0xdce3df12),
                scrim: hexa(0x00000099),
                fg: hex(0xdce1dd),
                ink_soft: hex(0xadb7b1),
                muted: hex(0x86938d),
                faint: hex(0x66726c),
                hairline: hex(0x282e2b),
                rule: hex(0x6a7670),
                accent: hex(0x56bcc9),
                accent_soft: hexa(0x56bcc926),
                accent_fg: hex(0x0e1211),
                mark: hexa(0xc9a84252),
                mark_fg: hex(0xf6ebc2),
                selection: hexa(0x56bcc938),
                danger: hex(0xee7770),
                danger_soft: hexa(0xee777026),
                ok: hex(0x74bc8d),
                prose_font: prose,
                ui_font: ui,
                mono_font: mono,
                ..Self::shared_metrics()
            }
        } else {
            Self {
                bg: hex(0xf3f4f1),
                sidebar: hex(0xe9ece8),
                raised: hex(0xfafbfa),
                hover: hexa(0x1b22200f),
                scrim: hexa(0x1217164d),
                fg: hex(0x1b201e),
                ink_soft: hex(0x3e4744),
                muted: hex(0x5b6662),
                faint: hex(0x7a8581),
                hairline: hex(0xd6dcd7),
                rule: hex(0x76817d),
                accent: hex(0x0e5f6e),
                accent_soft: hexa(0x0e5f6e1c),
                accent_fg: hex(0xfafbfa),
                mark: hexa(0xe8d474a6),
                mark_fg: hex(0x1b201e),
                selection: hexa(0x0e5f6e2e),
                danger: hex(0xad2628),
                danger_soft: hexa(0xad26281a),
                ok: hex(0x2b6947),
                prose_font: prose,
                ui_font: ui,
                mono_font: mono,
                ..Self::shared_metrics()
            }
        }
    }

    fn shared_metrics() -> Self {
        Self {
            bg: Hsla::default(),
            sidebar: Hsla::default(),
            raised: Hsla::default(),
            hover: Hsla::default(),
            scrim: Hsla::default(),
            fg: Hsla::default(),
            ink_soft: Hsla::default(),
            muted: Hsla::default(),
            faint: Hsla::default(),
            hairline: Hsla::default(),
            rule: Hsla::default(),
            accent: Hsla::default(),
            accent_soft: Hsla::default(),
            accent_fg: Hsla::default(),
            mark: Hsla::default(),
            mark_fg: Hsla::default(),
            selection: Hsla::default(),
            danger: Hsla::default(),
            danger_soft: Hsla::default(),
            ok: Hsla::default(),
            prose_font: SharedString::default(),
            ui_font: SharedString::default(),
            mono_font: SharedString::default(),
            prose_size: px(18.0),
            ui_size: px(14.0),
            small_size: px(13.0),
            meta_size: px(12.0),
            radius: px(8.0),
            radius_sm: px(5.0),
            measure: px(680.0),
            sidebar_width: px(304.0),
        }
    }

    /// Resolves fonts against what's installed, picks a palette that matches the
    /// window's appearance (with Linux desktop dark-mode fallback), and installs
    /// both Seton's and gpui-component's theme.
    pub fn install(window: &Window, cx: &mut App) {
        let dark = detect_dark_mode(window.appearance());
        let available = cx.text_system().all_font_names();
        let prose = pick_font(&available, PROSE_FONTS, "serif");
        let ui = pick_font(&available, UI_FONTS, ".SystemUIFont");
        let mono = pick_font(&available, MONO_FONTS, "monospace");

        let theme = Self::palette(dark, prose, ui, mono);
        theme.sync_component_theme(cx);
        cx.set_global(theme);
    }

    pub fn get(cx: &App) -> &Self {
        cx.global::<Self>()
    }

    fn sync_component_theme(&self, cx: &mut App) {
        let t = Theme::global_mut(cx);
        t.font_family = self.ui_font.clone();
        t.font_size = self.ui_size;
        t.mono_font_family = self.mono_font.clone();
        t.mono_font_size = self.small_size;
        t.radius = self.radius_sm;
        t.radius_lg = self.radius;
        t.shadow = false;

        let c = &mut t.colors;
        c.background = self.bg;
        c.foreground = self.fg;
        c.border = self.hairline;
        c.input = self.rule;
        c.ring = self.accent;
        c.caret = self.accent;
        c.selection = self.selection;
        c.muted = self.sidebar;
        c.muted_foreground = self.muted;
        c.accent = self.accent_soft;
        c.accent_foreground = self.fg;
        c.primary = self.accent;
        c.primary_hover = self.accent;
        c.primary_active = self.accent;
        c.primary_foreground = self.accent_fg;
        c.secondary = self.hover;
        c.secondary_foreground = self.fg;
        c.popover = self.raised;
        c.popover_foreground = self.fg;
        c.danger = self.danger;
        c.overlay = self.scrim;
        c.scrollbar = gpui::transparent_black();
        c.scrollbar_thumb = self.rule;
        c.scrollbar_thumb_hover = self.muted;
        c.list_hover = self.hover;
        c.list_active = self.accent_soft;
        c.list_active_border = self.accent;
        c.link = self.accent;
        c.link_hover = self.fg;
        c.blue = self.accent;
    }
}

fn detect_dark_mode(appearance: WindowAppearance) -> bool {
    if matches!(
        appearance,
        WindowAppearance::Dark | WindowAppearance::VibrantDark
    ) {
        return true;
    }
    #[cfg(target_os = "linux")]
    {
        linux_prefers_dark()
    }
    #[cfg(not(target_os = "linux"))]
    {
        false
    }
}

#[cfg(target_os = "linux")]
fn linux_prefers_dark() -> bool {
    use std::sync::OnceLock;

    static PREFERS_DARK: OnceLock<bool> = OnceLock::new();
    *PREFERS_DARK.get_or_init(|| {
        if let Ok(gtk_theme) = std::env::var("GTK_THEME")
            && gtk_theme.to_ascii_lowercase().contains("dark")
        {
            return true;
        }

        if let Ok(output) = std::process::Command::new("gsettings")
            .args(["get", "org.gnome.desktop.interface", "color-scheme"])
            .output()
            && output.status.success()
        {
            let stdout = String::from_utf8_lossy(&output.stdout).to_ascii_lowercase();
            if stdout.contains("prefer-dark") {
                return true;
            }
            if stdout.contains("prefer-light") {
                return false;
            }
        }

        if let Some(config_dir) = dirs::config_dir() {
            for rel in ["gtk-4.0/settings.ini", "gtk-3.0/settings.ini"] {
                if let Ok(contents) = std::fs::read_to_string(config_dir.join(rel)) {
                    for line in contents.lines() {
                        let trimmed = line.trim();
                        if let Some((key, val)) = trimmed.split_once('=')
                            && key.trim() == "gtk-application-prefer-dark-theme"
                        {
                            let v = val.trim().to_ascii_lowercase();
                            if v == "1" || v == "true" {
                                return true;
                            }
                        }
                    }
                }
            }
        }

        false
    })
}
