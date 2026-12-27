//! Settings drawer: connecting agents, link-title maintenance, tag renaming,
//! and a shortcut reference.

use std::time::Duration;

use gpui::{
    Animation, AnimationExt, ClipboardItem, Context, InteractiveElement, IntoElement,
    ParentElement, SharedString, StatefulInteractiveElement, Styled, Window, div, ease_out_quint,
    px,
};
use gpui_component::input::Input;

use super::SetonShell;
use super::widgets::{eyebrow, ghost_button, kbd, meta, rule, shortcut};
use crate::bridge::CoreHandle;
use crate::theme::SetonTheme;

impl SetonShell {
    pub(super) fn render_settings(
        &mut self,
        _window: &mut Window,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        let t = SetonTheme::get(cx).clone();
        let tags = self.library(cx).read(cx).editable_text_contexts().to_vec();
        let vault = CoreHandle::get(cx).paths().data_dir.display().to_string();
        let renaming = self.renaming.clone();

        let section = |title: &'static str| {
            div()
                .flex()
                .flex_col()
                .gap(px(10.0))
                .child(eyebrow(&t, title))
        };

        // Runs this very binary, so it works even when `seton` is not on PATH.
        let binary = std::env::current_exe()
            .map(|p| p.display().to_string())
            .unwrap_or_else(|_| "seton".into());
        let agents = section("Agents")
            .child(div().text_size(t.small_size).text_color(t.muted).child(
                "Let a local agent read your notes, tag them and mark them reviewed. \
                         It can't write, edit or delete notes. Run the command for your tool \
                         once in a terminal. In T3 Code, add it as an MCP server command.",
            ))
            .children(
                [
                    (
                        "Claude Code",
                        format!("claude mcp add --scope user seton -- \"{binary}\" mcp"),
                    ),
                    ("Codex", format!("codex mcp add seton -- \"{binary}\" mcp")),
                    ("T3 Code and other apps", format!("\"{binary}\" mcp")),
                ]
                .into_iter()
                .map(|(name, command)| {
                    let copied = command.clone();
                    div()
                        .flex()
                        .flex_col()
                        .gap(px(4.0))
                        .child(
                            div()
                                .flex()
                                .items_center()
                                .justify_between()
                                .child(name)
                                .child(
                                    ghost_button(
                                        &t,
                                        SharedString::from(format!("copy-{name}")),
                                        "Copy",
                                    )
                                    .mr(px(-8.0))
                                    .on_click(cx.listener(
                                        move |this, _, _, cx| {
                                            cx.write_to_clipboard(ClipboardItem::new_string(
                                                copied.clone(),
                                            ));
                                            this.workspace.update(cx, |ws, cx| {
                                                ws.show_toast("Command copied", cx)
                                            });
                                        },
                                    )),
                                ),
                        )
                        .child(
                            meta(&t)
                                .font_family(t.mono_font.clone())
                                .text_color(t.ink_soft)
                                .child(command),
                        )
                }),
            );

        let links = section("Link titles").child(
            div()
                .flex()
                .gap(px(6.0))
                .ml(px(-8.0))
                .child(
                    ghost_button(&t, "retry-failed", "Retry failed").on_click(cx.listener(
                        |this, _, _, cx| {
                            this.library(cx)
                                .update(cx, |l, cx| l.refresh_failed_url_titles(cx));
                        },
                    )),
                )
                .child(
                    ghost_button(&t, "refetch-all", "Refetch all").on_click(cx.listener(
                        |this, _, _, cx| {
                            this.library(cx)
                                .update(cx, |l, cx| l.refresh_all_url_titles(cx));
                        },
                    )),
                ),
        );

        let tag_rows = tags.into_iter().map(|tag| {
            let is_renaming = renaming.as_deref() == Some(tag.id.as_str());
            let id = tag.id.clone();
            let label = tag.label.clone();
            let hover = t.hover;
            let row = div()
                .id(SharedString::from(format!("tag-{}", tag.id)))
                .flex()
                .items_center()
                .justify_between()
                .gap(px(10.0))
                .mx(px(-8.0))
                .px(px(8.0))
                .min_h(px(30.0))
                .rounded(t.radius_sm);
            if is_renaming {
                row.bg(t.accent_soft)
                    .child(
                        div()
                            .flex_1()
                            .child(Input::new(&self.rename_input).appearance(false).px_0()),
                    )
                    .child(kbd(&t, "↵"))
                    .into_any_element()
            } else {
                row.cursor_pointer()
                    .hover(move |s| s.bg(hover))
                    .on_click(cx.listener(move |this, _, window, cx| {
                        this.renaming = Some(id.clone());
                        let value = label.clone();
                        this.rename_input.update(cx, |i, cx| {
                            i.set_value(value, window, cx);
                            i.focus(window, cx);
                        });
                        cx.notify();
                    }))
                    .child(
                        div()
                            .flex()
                            .gap(px(6.0))
                            .min_w_0()
                            .child(div().text_color(t.muted).child("#"))
                            .child(div().truncate().child(tag.label.clone())),
                    )
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap(px(10.0))
                            .child(meta(&t).child(tag.use_count.to_string()))
                            .child(meta(&t).text_color(t.muted).child("Rename")),
                    )
                    .into_any_element()
            }
        });

        let tags_section = section("Tags")
            .child(
                div()
                    .text_size(t.small_size)
                    .text_color(t.muted)
                    .child("Renaming a tag updates every note that uses it."),
            )
            .children(tag_rows);

        let alt = |key: &str| {
            if cfg!(target_os = "macos") {
                format!("⌥{key}")
            } else {
                format!("Alt+{key}")
            }
        };
        let groups: [(&str, Vec<(&str, String)>); 4] = [
            (
                "Writing",
                vec![
                    ("Save note", shortcut("Enter")),
                    ("New note", shortcut("N")),
                    ("Switch Write / Read", shortcut("E")),
                    ("Add tag or link", shortcut("T")),
                    ("Attach image", shortcut("Shift+I")),
                    ("Attach link from clipboard", alt("L")),
                    ("Keep tags for the next note", shortcut("P")),
                    ("Export selected", shortcut("Shift+E")),
                ],
            ),
            (
                "Notes list",
                vec![
                    ("Open note 1–10 (hold to see)", shortcut("1…0")),
                    ("Search", shortcut("K")),
                    ("Move through the list", "↑ ↓".into()),
                    ("Open highlighted note", "↵".into()),
                    ("Clear search, then back", "Esc".into()),
                    ("Clear the list's filter", "Esc".into()),
                    ("Show / hide notes", shortcut("B")),
                ],
            ),
            (
                "Margin",
                vec![
                    ("Show / hide margin", shortcut("M")),
                    ("Find related notes and tags", alt("S")),
                    ("Add suggested tag 1–5", alt("1…5")),
                ],
            ),
            (
                "Views",
                vec![
                    ("Map", shortcut("G")),
                    ("Calendar", shortcut("D")),
                    ("Calendar: move by day / week", "← → ↑ ↓".into()),
                    ("Calendar: month", "PgUp PgDn".into()),
                    ("Calendar: today", "T".into()),
                    ("Calendar: pick day, then its notes", "↵".into()),
                    ("Settings", shortcut(",")),
                ],
            ),
        ];
        let shortcuts = section("Shortcuts")
            .gap(px(16.0))
            .children(groups.into_iter().map(|(group, keys)| {
                div()
                    .flex()
                    .flex_col()
                    .gap(px(7.0))
                    .child(meta(&t).text_color(t.muted).child(group))
                    .children(keys.into_iter().map(|(what, key)| {
                        div()
                            .flex()
                            .items_center()
                            .justify_between()
                            .gap(px(12.0))
                            .text_size(t.small_size)
                            .text_color(t.ink_soft)
                            .child(what)
                            .child(kbd(&t, key))
                    }))
            }));

        let vault_section = section("Vault").child(
            meta(&t)
                .font_family(t.mono_font.clone())
                .text_color(t.ink_soft)
                .child(vault),
        );

        let drawer = div()
            .id("settings-drawer")
            .key_context("Settings")
            .track_focus(&self.settings_focus)
            .occlude()
            .absolute()
            .top_0()
            .bottom_0()
            .right_0()
            .w(px(380.0))
            .flex()
            .flex_col()
            .bg(t.raised)
            .border_l_1()
            .border_color(t.hairline)
            .shadow_lg()
            .child(
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .px(px(24.0))
                    .h(px(56.0))
                    .child(
                        div()
                            .text_size(px(16.0))
                            .font_weight(gpui::FontWeight::SEMIBOLD)
                            .child("Settings"),
                    )
                    .child(
                        ghost_button(&t, "settings-close", "Close")
                            .child(kbd(&t, "Esc"))
                            .on_click(cx.listener(|this, _, window, cx| {
                                this.close_settings(window, cx);
                            })),
                    ),
            )
            .child(rule(&t))
            .child(
                div()
                    .id("settings-body")
                    .flex()
                    .flex_col()
                    .flex_1()
                    .min_h_0()
                    .overflow_y_scroll()
                    .px(px(24.0))
                    .py(px(20.0))
                    .gap(px(28.0))
                    .child(agents)
                    .child(links)
                    .child(tags_section)
                    .child(shortcuts)
                    .child(vault_section),
            )
            .with_animation(
                "settings-in",
                Animation::new(Duration::from_millis(200)).with_easing(ease_out_quint()),
                |el, delta| el.mr(px(-24.0 * (1.0 - delta))).opacity(0.4 + 0.6 * delta),
            );

        div()
            .absolute()
            .inset_0()
            .child(
                div()
                    .id("settings-scrim")
                    .absolute()
                    .inset_0()
                    .bg(t.scrim)
                    .on_click(cx.listener(|this, _, window, cx| {
                        this.close_settings(window, cx);
                    })),
            )
            .child(drawer)
    }
}
