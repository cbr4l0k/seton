use std::ffi::OsString;

use clap::{Args, Parser, Subcommand};
use seton_core::CapturePrefill;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Command {
    Main,
    Capture {
        toggle: bool,
        prefill: CapturePrefill,
    },
    CloseCapture,
    /// Spawned by browsers for the Seton extension, never by hand.
    NativeHost,
    /// Local MCP server over stdin/stdout, started by agents such as Claude Code.
    Mcp,
}

#[derive(Parser, Debug)]
#[command(
    name = "seton",
    version,
    about = "Open or focus the main Seton window when run with no subcommand"
)]
struct Cli {
    #[command(subcommand)]
    command: Option<CliCommand>,
}

#[derive(Subcommand, Debug)]
enum CliCommand {
    /// Summon the floating quick-capture overlay bar
    Capture(CaptureArgs),

    /// Local MCP server (stdio) that lets agents read and tag notes
    Mcp,

    /// Spawned by browsers for the Seton extension
    #[command(hide = true)]
    NativeHost {
        /// Extra arguments appended by browsers (manifest path, extension origin, etc.)
        #[arg(trailing_var_arg = true, allow_hyphen_values = true, num_args = 0..)]
        _args: Vec<OsString>,
    },
}

#[derive(Args, Debug)]
struct CaptureArgs {
    /// Toggle the overlay (close if focused, otherwise open) [default when no prefill]
    #[arg(long, overrides_with = "open")]
    toggle: bool,

    /// Always open/focus the overlay without toggling it closed
    #[arg(long, alias = "no-toggle", overrides_with = "toggle")]
    open: bool,

    /// Force-close the capture overlay (and terminate Seton if its UI is hung)
    #[arg(long)]
    close: bool,

    /// Pre-attach a text tag (repeatable)
    #[arg(long = "tag", value_name = "TAG")]
    tags: Vec<String>,

    /// Pre-attach a URL context (repeatable)
    #[arg(long = "url", value_name = "URL")]
    urls: Vec<String>,

    /// Pre-fill the note body
    #[arg(long, value_name = "TEXT")]
    text: Option<String>,

    /// Enable sticky tags for this capture session
    #[arg(long, overrides_with = "no_sticky")]
    sticky: bool,

    /// Disable sticky tags for this capture session
    #[arg(long, overrides_with = "sticky")]
    no_sticky: bool,
}

impl From<Cli> for Command {
    fn from(cli: Cli) -> Self {
        match cli.command {
            None => Command::Main,
            Some(CliCommand::Mcp) => Command::Mcp,
            Some(CliCommand::NativeHost { .. }) => Command::NativeHost,
            Some(CliCommand::Capture(args)) => {
                if args.close {
                    return Command::CloseCapture;
                }

                let explicit_toggle = if args.toggle {
                    Some(true)
                } else if args.open {
                    Some(false)
                } else {
                    None
                };

                let sticky = if args.sticky {
                    Some(true)
                } else if args.no_sticky {
                    Some(false)
                } else {
                    None
                };

                let prefill = CapturePrefill {
                    tags: args.tags,
                    urls: args.urls,
                    text: args.text,
                    sticky,
                    ..Default::default()
                };

                let toggle = explicit_toggle.unwrap_or_else(|| prefill.is_empty());
                Command::Capture { toggle, prefill }
            }
        }
    }
}

pub fn parse() -> Command {
    Cli::parse().into()
}

#[cfg(test)]
mod tests {
    use clap::error::ErrorKind;

    use super::*;

    fn parse_from(slice: &[&str]) -> Result<Command, clap::Error> {
        Cli::try_parse_from(slice).map(Command::from)
    }

    #[test]
    fn parses_main_help_and_version() {
        assert_eq!(parse_from(&["seton"]).unwrap(), Command::Main);
        assert_eq!(
            parse_from(&["seton", "--help"]).unwrap_err().kind(),
            ErrorKind::DisplayHelp
        );
        assert_eq!(
            parse_from(&["seton", "-h"]).unwrap_err().kind(),
            ErrorKind::DisplayHelp
        );
        assert_eq!(
            parse_from(&["seton", "capture", "--help"]).unwrap_err().kind(),
            ErrorKind::DisplayHelp
        );
        assert_eq!(
            parse_from(&["seton", "--version"]).unwrap_err().kind(),
            ErrorKind::DisplayVersion
        );
        assert_eq!(
            parse_from(&["seton", "-V"]).unwrap_err().kind(),
            ErrorKind::DisplayVersion
        );
        assert_eq!(
            parse_from(&["seton", "native-host", "/manifest.json", "seton@x"]).unwrap(),
            Command::NativeHost
        );
        assert_eq!(parse_from(&["seton", "mcp"]).unwrap(), Command::Mcp);
        assert_eq!(
            parse_from(&["seton", "mcp", "--help"]).unwrap_err().kind(),
            ErrorKind::DisplayHelp
        );
        assert!(parse_from(&["seton", "mcp", "--port"]).is_err());
    }

    #[test]
    fn parses_capture_defaults_and_flags() {
        assert_eq!(
            parse_from(&["seton", "capture"]).unwrap(),
            Command::Capture {
                toggle: true,
                prefill: CapturePrefill::default(),
            }
        );

        assert_eq!(
            parse_from(&["seton", "capture", "--open"]).unwrap(),
            Command::Capture {
                toggle: false,
                prefill: CapturePrefill::default(),
            }
        );

        assert_eq!(
            parse_from(&["seton", "capture", "--no-toggle"]).unwrap(),
            Command::Capture {
                toggle: false,
                prefill: CapturePrefill::default(),
            }
        );

        assert_eq!(
            parse_from(&["seton", "capture", "--close"]).unwrap(),
            Command::CloseCapture
        );

        assert_eq!(
            parse_from(&[
                "seton",
                "capture",
                "--tag",
                "reading",
                "--tag=rust",
                "--url",
                "https://example.com",
                "--text",
                "quick thought",
                "--sticky",
            ])
            .unwrap(),
            Command::Capture {
                toggle: false,
                prefill: CapturePrefill {
                    tags: vec!["reading".into(), "rust".into()],
                    urls: vec!["https://example.com".into()],
                    text: Some("quick thought".into()),
                    sticky: Some(true),
                    ..Default::default()
                },
            }
        );

        // Explicit --toggle wins even when prefill is provided.
        assert_eq!(
            parse_from(&["seton", "capture", "--toggle", "--tag", "work"]).unwrap(),
            Command::Capture {
                toggle: true,
                prefill: CapturePrefill {
                    tags: vec!["work".into()],
                    ..Default::default()
                },
            }
        );
    }

    #[test]
    fn rejects_unknown_flags_and_missing_values() {
        assert!(parse_from(&["seton", "--bogus"]).is_err());
        assert!(parse_from(&["seton", "capture", "--bogus"]).is_err());
        assert!(parse_from(&["seton", "capture", "--tag"]).is_err());
        assert!(parse_from(&["seton", "capture", "--url"]).is_err());
        assert!(parse_from(&["seton", "capture", "--text"]).is_err());
    }
}
