//! The scholar's page: a serene writing column on the left and, past a
//! hairline, the Living Margin — where tags, references, images and related
//! past notes gather beside the prose instead of piling up beneath it.

use std::collections::HashMap;
use std::path::PathBuf;

use gpui::prelude::FluentBuilder;
use gpui::{
    AnyElement, Context, Div, HighlightStyle, InteractiveElement, IntoElement, ObjectFit,
    ParentElement, SharedString, StatefulInteractiveElement, Styled, StyledImage, StyledText,
    Window, div, img, px, relative,
};
use gpui_component::input::{Input, Textarea};
use seton_core::logic::contexts::{DraftCaptureContext, DraftImage, url_display_host};
use seton_core::logic::format::format_history_timestamp;
use seton_core::logic::memory::RecallGrade;
use seton_core::logic::resonance::{GhostReason, GhostTag, ResonantEcho};

use super::widgets::TEXTAREA_INSET;
use super::widgets::{
    ChipAction, ChipLook, alt_key, chip_body, chip_button, chip_divider, context_chip,
    ghost_button, ghost_tag_pill, kbd, meta, mod_key, plain_tip, primary_button, quote_block, tip,
    url_host,
};
use super::{MARGIN_WIDTH, SetonShell};
use crate::actions::{
    AttachImage, FocusContextInput, NewNote, PasteImage, SaveNote, SuggestMarginalia, ToggleMargin,
    ToggleStickyContexts,
};
use crate::theme::SetonTheme;

/// Everything the margin shows, read out of the draft before rendering so the
/// margin's listeners can borrow the shell freely.
struct MarginModel {
    contexts: Vec<DraftCaptureContext>,
    inline_tags: Vec<String>,
    ghosts: Vec<GhostTag>,
    echoes: Vec<ResonantEcho>,
    /// Graded recall attempts for echoes the writer has recalled or revealed.
    revealed: HashMap<String, RecallGrade>,
    /// Echo ids whose recall attempt is being graded right now.
    grading: Vec<String>,
    prose_urls: Vec<String>,
    filters: Vec<String>,
    sticky: bool,
    /// Nothing written yet, so there is nothing to suggest from.
    body_empty: bool,
}

/// Side padding inside the margin column.
const MARGIN_PAD: f32 = 20.0;

impl SetonShell {
    pub(super) fn render_editor(
        &mut self,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        let t = SetonTheme::get(cx).clone();
        let prose_urls = self.unattached_prose_urls(cx);
        let ws = self.workspace.read(cx);
        let draft = ws.draft.read(cx);
        let library = ws.library.read(cx);

        let editing_id = draft.editing_note_id().map(str::to_string);
        let editing_date = editing_id.as_ref().and_then(|id| {
            library
                .recent()
                .iter()
                .find(|n| &n.id == id)
                .map(|n| format_history_timestamp(&n.updated_at))
        });
        let words = draft.body().split_whitespace().count();
        let dirty = draft.is_dirty();
        let saving = draft.is_saving();
        let reviewed = draft.is_reviewed();
        let model = MarginModel {
            contexts: draft.contexts().to_vec(),
            inline_tags: draft.inline_prose_tags(),
            ghosts: draft.ghost_tags().to_vec(),
            echoes: draft.echoes().to_vec(),
            revealed: draft
                .echoes()
                .iter()
                .filter_map(|e| {
                    draft
                        .revealed_recall(&e.id)
                        .map(|g| (e.id.clone(), g.clone()))
                })
                .collect(),
            grading: draft
                .echoes()
                .iter()
                .filter(|e| draft.is_grading_recall(&e.id))
                .map(|e| e.id.clone())
                .collect(),
            prose_urls,
            filters: library.active_filter_labels().to_vec(),
            sticky: draft.sticky_contexts(),
            body_empty: draft.body().trim().is_empty(),
        };
        let armed_delete = editing_id.is_some() && self.pending_delete == editing_id;
        let reading = self.preview;

        let docked = self.margin_docked(&t, window);
        let drawer = !self.margin_fits(&t, window) && self.margin_peek;
        let margin_items = model.contexts.len()
            + model.inline_tags.len()
            + model.ghosts.len()
            + model.echoes.len();
        let tag_labels: Vec<String> = model
            .contexts
            .iter()
            .filter_map(|c| c.text_label().map(str::to_string))
            .chain(model.inline_tags.iter().cloned())
            .collect();

        // ── status line ─────────────────────────────────────────────────
        // One slot: what the note is at rest, or what is happening to it now.
        let status = meta(&t).min_w_0().truncate();
        let status = if saving {
            status.child("Saving…")
        } else if self.just_saved {
            status.text_color(t.ok).child("Saved")
        } else if dirty {
            status.text_color(t.ink_soft).child("Unsaved")
        } else {
            match (&editing_id, editing_date) {
                (Some(_), Some(date)) => status.child(format!("Edited {date}")),
                (Some(_), None) => status.child("Editing"),
                (None, _) => status.child("New note"),
            }
        };

        // Margin toggle: quiet when the margin is beside you; when it is tucked
        // away it carries a count of what it holds.
        let margin_shown = docked || drawer;
        let margin_toggle = ghost_button(&t, "toggle-margin", "Margin")
            .when(margin_shown, |el| el.text_color(t.fg))
            .when(!margin_shown && margin_items > 0, |el| {
                el.child(
                    div()
                        .flex()
                        .items_center()
                        .gap(px(4.0))
                        .h(px(16.0))
                        .px(px(6.0))
                        .rounded(px(999.0))
                        .bg(t.fg)
                        .text_color(t.bg)
                        .text_size(px(11.0))
                        .child(margin_items.to_string()),
                )
            })
            .tooltip(tip("Show or hide the margin", ToggleMargin, "Workspace"))
            .on_click(cx.listener(|this, _, window, cx| {
                this.on_toggle_margin(&ToggleMargin, window, cx);
            }));

        let rail_toggle = self.render_rail_toggle(window, cx);
        let mode_switch = self.render_mode_switch(&t, cx);
        let top = div()
            .flex()
            .flex_none()
            .items_center()
            .justify_between()
            .h(px(48.0))
            .px(px(24.0))
            .child(
                div()
                    .flex()
                    .items_center()
                    .min_w_0()
                    .gap(px(12.0))
                    .children(rail_toggle)
                    .child(mode_switch)
                    .child(status)
                    .when(editing_id.is_some() && !dirty && !saving, |el| {
                        el.child(
                            ghost_button(
                                &t,
                                "toggle-reviewed",
                                if reviewed { "Reviewed" } else { "Unreviewed" },
                            )
                            .flex_none()
                            .ml(px(-8.0))
                            .text_size(t.meta_size)
                            .tooltip(plain_tip(if reviewed {
                                "Click to put this note back in the unreviewed list"
                            } else {
                                "Agents tag unreviewed notes. Click to mark it reviewed."
                            }))
                            .on_click(cx.listener(
                                move |this, _, _, cx| {
                                    this.draft(cx)
                                        .update(cx, |d, cx| d.set_reviewed(!reviewed, cx));
                                },
                            )),
                        )
                    }),
            )
            .child(
                div()
                    .flex()
                    .flex_none()
                    .items_center()
                    .gap(px(4.0))
                    .when(editing_id.is_some(), |el| {
                        let id = editing_id.clone().unwrap_or_default();
                        el.child(
                            ghost_button(
                                &t,
                                "delete-current",
                                if armed_delete { "Delete?" } else { "Delete" },
                            )
                            .when(armed_delete, |el| el.bg(t.danger).text_color(t.accent_fg))
                            .tooltip(plain_tip(if armed_delete {
                                "Click again to delete for good"
                            } else {
                                "Delete this note"
                            }))
                            .on_click(cx.listener(
                                move |this, _, _, cx| {
                                    this.arm_or_delete(id.clone(), cx);
                                },
                            )),
                        )
                    })
                    .child(
                        ghost_button(&t, "new-note", "New")
                            .tooltip(tip("New note", NewNote, "Workspace"))
                            .on_click(cx.listener(|this, _, window, cx| {
                                this.on_new(&NewNote, window, cx);
                            })),
                    )
                    .child(div().w(px(1.0)).h(px(14.0)).mx(px(4.0)).bg(t.hairline))
                    .child(margin_toggle),
            );

        // ── prose ───────────────────────────────────────────────────────
        let body = self.draft(cx).read(cx).body().to_string();
        let prose = div()
            .key_context("Editor")
            .relative()
            .flex_1()
            .min_h_0()
            .w_full()
            .max_w(t.measure)
            .overflow_hidden()
            .font_family(t.prose_font.clone())
            .child(
                div()
                    .absolute()
                    .top(px(28.0))
                    .bottom(px(12.0))
                    // The text area insets its text, so shift it back to share an
                    // edge with Read mode and the footer.
                    .left(px(if reading { 32.0 } else { 32.0 - TEXTAREA_INSET }))
                    .right(px(if reading { 32.0 } else { 32.0 - TEXTAREA_INSET }))
                    .child(if reading {
                        self.render_preview(&t, &body, window, cx)
                    } else {
                        Textarea::new(&self.editor_input)
                            .appearance(false)
                            .h_full()
                            .text_size(t.prose_size)
                            .line_height(relative(1.7))
                            .text_color(t.fg)
                            .p_0()
                            .into_any_element()
                    }),
            );

        // ── writing footer: count, the note's tags, save ──
        // Tags read as part of the note's fine print; the margin, when open,
        // already shows them.
        let tag_line = (!margin_shown && !tag_labels.is_empty()).then(|| {
            let shown = tag_labels
                .iter()
                .take(3)
                .map(|l| format!("#{l}"))
                .collect::<Vec<_>>()
                .join("  ");
            let more = tag_labels.len().saturating_sub(3);
            let fg = t.fg;
            meta(&t)
                .id("footer-tags")
                .flex()
                .min_w_0()
                .gap(px(8.0))
                .cursor_pointer()
                .hover(move |s| s.text_color(fg))
                .tooltip(tip("Show in the margin", ToggleMargin, "Workspace"))
                .on_click(cx.listener(|this, _, window, cx| {
                    this.on_toggle_margin(&ToggleMargin, window, cx);
                }))
                .child(div().min_w_0().truncate().child(shown))
                .when(more > 0, |el| {
                    el.child(div().flex_none().child(format!("+{more}")))
                })
        });
        let footer = div()
            .flex()
            .flex_none()
            .items_center()
            .justify_between()
            .gap(px(12.0))
            .w_full()
            .max_w(t.measure)
            .h(px(52.0))
            .px(px(32.0))
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap(px(14.0))
                    .min_w_0()
                    .child(meta(&t).flex_none().child(match words {
                        0 => "0 words".to_string(),
                        1 => "1 word".to_string(),
                        n => format!("{n} words"),
                    }))
                    .children(tag_line),
            )
            .child(
                div()
                    .flex()
                    .flex_none()
                    .items_center()
                    .gap(px(2.0))
                    .when(!reading, |el| {
                        el.child(
                            ghost_button(&t, "attach-image", "Attach image")
                                .tooltip(tip("Attach image", AttachImage, "Workspace"))
                                .on_click(cx.listener(|this, _, window, cx| {
                                    this.on_attach_image(&AttachImage, window, cx);
                                })),
                        )
                        .child(ghost_button(&t, "paste-image", "Paste image").on_click(
                            cx.listener(|this, _, window, cx| {
                                this.on_paste_image(&PasteImage, window, cx);
                            }),
                        ))
                        .child(div().w(px(10.0)))
                    })
                    .child(
                        primary_button(&t, "save-note", "Save")
                            .when(saving, |el| el.opacity(0.6))
                            .child(
                                div()
                                    .text_size(px(11.0))
                                    .opacity(0.8)
                                    .child(format!("{}↵", mod_key())),
                            )
                            .on_click(cx.listener(|this, _, window, cx| {
                                this.on_save(&SaveNote, window, cx);
                            })),
                    ),
            );

        let writing = div()
            .flex()
            .flex_col()
            .flex_1()
            .min_w_0()
            .h_full()
            .child(top)
            .child(
                div()
                    .flex()
                    .flex_col()
                    .items_center()
                    .flex_1()
                    .min_h_0()
                    .child(prose)
                    .child(footer),
            );

        let margin = (docked || drawer).then(|| self.render_margin(&t, model, window, cx));

        div()
            .relative()
            .flex()
            .flex_row()
            .size_full()
            .child(writing)
            .map(|el| match margin {
                Some(margin) if docked => el.child(
                    div()
                        .flex_none()
                        .w(px(MARGIN_WIDTH))
                        .h_full()
                        .border_l_1()
                        .border_color(t.hairline)
                        .bg(t.sidebar)
                        .child(margin),
                ),
                Some(margin) => el
                    .child(
                        div()
                            .id("margin-scrim")
                            .absolute()
                            .inset_0()
                            .bg(t.scrim)
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.margin_peek = false;
                                cx.notify();
                            })),
                    )
                    .child(
                        div()
                            .id("margin-drawer")
                            .occlude()
                            .absolute()
                            .top_0()
                            .bottom_0()
                            .right_0()
                            .w(px(MARGIN_WIDTH))
                            .border_l_1()
                            .border_color(t.rule)
                            .bg(t.sidebar)
                            .shadow_lg()
                            .child(margin),
                    ),
                None => el,
            })
    }

    // ── the Living Margin ───────────────────────────────────────────────────

    fn render_margin(
        &mut self,
        t: &SetonTheme,
        m: MarginModel,
        window: &mut Window,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let tags = self.render_tags_section(t, &m, cx);
        let refs = self.render_refs_section(t, &m, cx);
        let plates = self.render_plates_section(t, &m, cx);
        let echoes = self.render_echoes_section(t, &m, window, cx);
        let body_empty = m.body_empty;

        let header = div()
            .flex()
            .flex_none()
            .items_center()
            .justify_between()
            .h(px(48.0))
            .px(px(MARGIN_PAD))
            .child(
                div()
                    .flex()
                    .items_center()
                    .gap(px(6.0))
                    .child(
                        div()
                            .text_size(t.small_size)
                            .font_weight(gpui::FontWeight::SEMIBOLD)
                            .text_color(t.fg)
                            .child("Margin"),
                    )
                    .when(!body_empty, |el| {
                        el.child(
                            ghost_button(t, "margin-suggest", "Suggest")
                                .tooltip(tip(
                                    "Find related notes and tags",
                                    SuggestMarginalia,
                                    "Workspace",
                                ))
                                .on_click(cx.listener(|this, _, window, cx| {
                                    this.on_suggest_marginalia(&SuggestMarginalia, window, cx);
                                })),
                        )
                    }),
            )
            .child(
                div()
                    .id("margin-close")
                    .flex()
                    .items_center()
                    .justify_center()
                    .size(px(24.0))
                    .mr(px(-6.0))
                    .rounded(t.radius_sm)
                    .text_color(t.muted)
                    .cursor_pointer()
                    .hover({
                        let (hover, fg) = (t.hover, t.fg);
                        move |s| s.bg(hover).text_color(fg)
                    })
                    .on_click(cx.listener(|this, _, window, cx| {
                        this.on_toggle_margin(&ToggleMargin, window, cx);
                    }))
                    .tooltip(tip("Hide the margin", ToggleMargin, "Workspace"))
                    .child("×"),
            );

        div()
            .flex()
            .flex_col()
            .size_full()
            .child(header)
            .child(
                div()
                    .id("living-margin")
                    .flex()
                    .flex_col()
                    .flex_1()
                    .min_h_0()
                    .pb(px(28.0))
                    .gap(px(22.0))
                    .overflow_y_scroll()
                    .track_scroll(&self.margin_scroll)
                    .children(refs)
                    .children(plates)
                    .children(echoes)
                    .child(tags),
            )
            .into_any_element()
    }

    /// Tags — attached pills, `#tags` written in the prose, and ghosts the
    /// prose suggests. Last in the margin: tagging is an extra, not the task.
    fn render_tags_section(
        &mut self,
        t: &SetonTheme,
        m: &MarginModel,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let reading = self.preview;
        let mut pills: Vec<AnyElement> = Vec::new();

        for (ix, item) in m.contexts.iter().enumerate() {
            let DraftCaptureContext::Text { label } = item else {
                continue;
            };
            let group = SharedString::from(format!("tag-{ix}"));
            let filtered = m.filters.iter().any(|f| f.eq_ignore_ascii_case(label));
            let look = ChipLook {
                armed: false,
                sticky: m.sticky,
                filtered,
            };
            let tag = label.clone();
            pills.push(
                context_chip(t, ("tag", ix), group.clone(), look)
                    .max_w(px(MARGIN_WIDTH - 2.0 * MARGIN_PAD))
                    .child(
                        chip_body(t, ("tag-body", ix), true)
                            .on_click(cx.listener(move |this, _, window, cx| {
                                this.filter_by_tag(tag.clone(), window, cx);
                            }))
                            .child(div().text_color(t.muted).child("#"))
                            .child(div().min_w_0().truncate().child(label.clone())),
                    )
                    .when(!reading, |el| {
                        el.child(chip_divider(t)).child(
                            chip_button(t, ("tag-x", ix), group, ChipAction::Remove).on_click(
                                cx.listener(move |this, _, _, cx| {
                                    cx.stop_propagation();
                                    this.draft(cx).update(cx, |d, cx| d.remove_context(ix, cx));
                                }),
                            ),
                        )
                    })
                    .into_any_element(),
            );
        }

        // Tags written in the prose: no frame and no remove button, because the
        // prose owns them.
        for (ix, label) in m.inline_tags.iter().enumerate() {
            let tag = label.clone();
            let fg = t.fg;
            pills.push(
                div()
                    .id(("prose-tag", ix))
                    .flex()
                    .flex_none()
                    .items_center()
                    .gap(px(1.0))
                    .h(px(24.0))
                    .px(px(2.0))
                    .text_size(t.small_size)
                    .text_color(t.ink_soft)
                    .cursor_pointer()
                    .hover(move |s| s.text_color(fg))
                    .tooltip(plain_tip("Tagged in the text. Click to filter notes."))
                    .on_click(cx.listener(move |this, _, window, cx| {
                        this.filter_by_tag(tag.clone(), window, cx);
                    }))
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .border_b_1()
                            .border_dashed()
                            .border_color(t.muted)
                            .child(div().text_color(t.muted).child("#"))
                            .child(div().max_w(px(180.0)).truncate().child(label.clone())),
                    )
                    .into_any_element(),
            );
        }

        let has_tags = !pills.is_empty();
        let pill_flow = has_tags.then(|| {
            div()
                .flex()
                .flex_wrap()
                .items_center()
                .gap(px(6.0))
                .children(pills)
        });
        // Ghosts: what the prose seems to be about. Hidden while reading so
        // nothing in Read mode can change the note.
        let ghosts = (!reading && !m.ghosts.is_empty()).then(|| {
            let rows = m.ghosts.iter().enumerate().map(|(ix, g)| {
                let reason = match &g.reason {
                    GhostReason::ProseMatch(term) => meta(t).child(format!("“{term}”")),
                    GhostReason::CoOccursWith(seed) => meta(t).child(format!("via #{seed}")),
                };
                let label = g.label.clone();
                let (danger, danger_soft) = (t.danger, t.danger_soft);
                div()
                    .id(("ghost-row", ix))
                    .flex()
                    .items_center()
                    .gap(px(8.0))
                    .h(px(26.0))
                    .child(kbd(t, alt_key(ix + 1)).text_color(t.muted))
                    .child(
                        ghost_tag_pill(t, ("ghost", ix), &g.label, g.strength)
                            .max_w(px(120.0))
                            .on_click(cx.listener(move |this, _, _, cx| {
                                this.promote_ghost_slot(ix, cx);
                            })),
                    )
                    .child(
                        div()
                            .flex_1()
                            .min_w_0()
                            .truncate()
                            .text_color(t.muted)
                            .child(reason),
                    )
                    .child(
                        div()
                            .id(("ghost-x", ix))
                            .flex()
                            .flex_none()
                            .items_center()
                            .justify_center()
                            .size(px(24.0))
                            .rounded(px(999.0))
                            .text_size(px(13.0))
                            .text_color(t.muted)
                            .cursor_pointer()
                            .hover(move |s| s.bg(danger_soft).text_color(danger))
                            .on_click(cx.listener(move |this, _, _, cx| {
                                cx.stop_propagation();
                                this.dismiss_ghost(label.clone(), cx);
                            }))
                            .child("×"),
                    )
            });
            div()
                .flex()
                .flex_col()
                .gap(px(2.0))
                .child(meta(t).pb(px(2.0)).child("Suggested"))
                .children(rows)
        });

        // Tagging is optional, so it is one quiet button that opens the picker.
        // Sticky shows only while it is on, so the mode is never hidden.
        let controls = (!reading).then(|| {
            div()
                .flex()
                .items_center()
                .mr(px(-8.0))
                .when(m.sticky, |el| {
                    el.child(
                        ghost_button(t, "margin-sticky", "Sticky")
                            .text_size(t.meta_size)
                            .bg(t.accent_soft)
                            .text_color(t.fg)
                            .tooltip(tip(
                                "Tags stay for the next note. Click to turn off.",
                                ToggleStickyContexts,
                                "Workspace",
                            ))
                            .on_click(cx.listener(|this, _, window, cx| {
                                this.on_toggle_sticky(&ToggleStickyContexts, window, cx);
                            })),
                    )
                })
                .child(
                    ghost_button(t, "margin-add-tag", "Add")
                        .text_size(t.meta_size)
                        .tooltip(tip("Add a tag or link", FocusContextInput, "Workspace"))
                        .on_click(cx.listener(|this, _, window, cx| {
                            this.open_tag_palette(window, cx);
                        })),
                )
        });

        let tag_count = m
            .contexts
            .iter()
            .filter(|c| matches!(c, DraftCaptureContext::Text { .. }))
            .count()
            + m.inline_tags.len();
        section(t, "Tags", (tag_count > 0).then_some(tag_count), controls)
            .children(pill_flow)
            .children(ghosts)
            .into_any_element()
    }

    /// Links — attached links as cards with real titles, and links
    /// found in the prose offered as dashed ghost cards to pin.
    fn render_refs_section(
        &mut self,
        t: &SetonTheme,
        m: &MarginModel,
        cx: &mut Context<Self>,
    ) -> Option<AnyElement> {
        let reading = self.preview;
        let mut cards: Vec<AnyElement> = Vec::new();

        for (ix, item) in m.contexts.iter().enumerate() {
            let DraftCaptureContext::Url {
                url,
                display_label,
                status,
                quote,
            } = item
            else {
                continue;
            };
            let host = url_host(url);
            let titled = display_label
                .as_ref()
                .filter(|l| !l.trim().is_empty())
                .cloned();
            // Status only when there is something to report.
            let state = match (&titled, status.as_deref()) {
                (Some(_), _) => None,
                (None, Some("failed")) => Some("No title found"),
                (None, _) => Some("Fetching title…"),
            };
            let title = titled.unwrap_or_else(|| url.clone());
            let group = SharedString::from(format!("ref-{ix}"));
            let (open, copy) = (url.clone(), url.clone());
            let (rule, raised) = (t.rule, t.raised);

            cards.push(
                div()
                    .id(("ref", ix))
                    .group(group.clone())
                    .relative()
                    .flex()
                    .flex_col()
                    .gap(px(4.0))
                    .px(px(11.0))
                    .py(px(9.0))
                    .rounded(t.radius_sm)
                    .border_1()
                    .border_color(t.hairline)
                    .bg(t.bg)
                    .cursor_pointer()
                    .hover(move |s| s.border_color(rule).bg(raised))
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.open_url(&open, cx);
                    }))
                    .child(
                        div()
                            .flex()
                            .items_center()
                            .gap(px(6.0))
                            .pr(px(46.0))
                            .child(meta(t).min_w_0().truncate().child(host))
                            .when_some(state, |el, s| {
                                el.child(meta(t).flex_none().text_color(t.muted).child(s))
                            }),
                    )
                    .child(
                        div()
                            .text_size(t.small_size)
                            .line_height(relative(1.4))
                            .text_color(t.fg)
                            .line_clamp(2)
                            .child(title),
                    )
                    .when_some(quote.as_deref(), |el, quote| {
                        el.child(quote_block(t, quote, 6))
                    })
                    .child(
                        div()
                            .absolute()
                            .top(px(5.0))
                            .right(px(4.0))
                            .flex()
                            .items_center()
                            .child(
                                chip_button(t, ("ref-copy", ix), group.clone(), ChipAction::Copy)
                                    .on_click(cx.listener(move |this, _, _, cx| {
                                        cx.stop_propagation();
                                        this.copy_url(&copy, cx);
                                    })),
                            )
                            .when(!reading, |el| {
                                el.child(
                                    chip_button(t, ("ref-x", ix), group, ChipAction::Remove)
                                        .on_click(cx.listener(move |this, _, _, cx| {
                                            cx.stop_propagation();
                                            this.draft(cx)
                                                .update(cx, |d, cx| d.remove_context(ix, cx));
                                        })),
                                )
                            }),
                    )
                    .into_any_element(),
            );
        }

        // Links that only live in the prose: dashed, faint, one click to pin.
        for (ix, url) in m.prose_urls.iter().take(4).enumerate() {
            let host = url_display_host(url);
            let path = url
                .split_once("://")
                .map(|(_, rest)| rest)
                .unwrap_or(url)
                .split_once('/')
                .map(|(_, p)| format!("/{p}"))
                .unwrap_or_default();
            let (open, pin) = (url.clone(), url.clone());
            let (rule, hover) = (t.rule, t.hover);
            cards.push(
                div()
                    .id(("prose-ref", ix))
                    .flex()
                    .items_center()
                    .gap(px(8.0))
                    .px(px(11.0))
                    .py(px(7.0))
                    .rounded(t.radius_sm)
                    .border_1()
                    .border_dashed()
                    .border_color(t.rule)
                    .cursor_pointer()
                    .hover(move |s| s.border_color(rule).bg(hover))
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.open_url(&open, cx);
                    }))
                    .child(
                        div()
                            .flex()
                            .flex_col()
                            .flex_1()
                            .min_w_0()
                            .child(
                                div()
                                    .text_size(t.small_size)
                                    .text_color(t.ink_soft)
                                    .truncate()
                                    .child(host),
                            )
                            .when(!path.is_empty() && path != "/", |el| {
                                el.child(meta(t).text_color(t.muted).truncate().child(path))
                            }),
                    )
                    .when(!reading, |el| {
                        el.child(
                            ghost_button(t, ("prose-ref-pin", ix), "Pin")
                                .text_size(t.meta_size)
                                .tooltip(plain_tip("Attach this link to the note"))
                                .on_click(cx.listener(move |this, _, _, cx| {
                                    cx.stop_propagation();
                                    this.attach_prose_url(pin.clone(), cx);
                                })),
                        )
                    })
                    .into_any_element(),
            );
        }

        if cards.is_empty() {
            return None;
        }
        let count = m
            .contexts
            .iter()
            .filter(|c| matches!(c, DraftCaptureContext::Url { .. }))
            .count();
        Some(
            section(t, "Links", (count > 0).then_some(count), None)
                .child(div().flex().flex_col().gap(px(8.0)).children(cards))
                .into_any_element(),
        )
    }

    /// Images — attached images, three to a row.
    fn render_plates_section(
        &mut self,
        t: &SetonTheme,
        m: &MarginModel,
        cx: &mut Context<Self>,
    ) -> Option<AnyElement> {
        let reading = self.preview;
        let mut plates: Vec<AnyElement> = Vec::new();

        for (ix, item) in m.contexts.iter().enumerate() {
            let DraftCaptureContext::Image(image) = item else {
                continue;
            };
            let name = image.display_name();
            let source: Option<gpui::ImageSource> = match image {
                DraftImage::Pasted {
                    bytes, mime_type, ..
                } => self.pasted_image(bytes, mime_type).map(Into::into),
                other => other.preview_path().map(|p| PathBuf::from(p).into()),
            };
            plates.push(
                div()
                    .id(("plate", ix))
                    .relative()
                    .flex_none()
                    .size(px(72.0))
                    .rounded(t.radius_sm)
                    .overflow_hidden()
                    .border_1()
                    .border_color(t.hairline)
                    .bg(t.bg)
                    .map(|el| match source {
                        Some(src) => el.child(
                            img(src)
                                .size_full()
                                .object_fit(ObjectFit::Cover)
                                .with_fallback({
                                    let t = t.clone();
                                    let name = name.clone();
                                    move || {
                                        meta(&t).p(px(6.0)).child(name.clone()).into_any_element()
                                    }
                                }),
                        ),
                        None => el.child(meta(t).p(px(6.0)).child(name.clone())),
                    })
                    .when(!reading, |el| {
                        el.child(
                            div()
                                .id(("plate-x", ix))
                                .absolute()
                                .top(px(3.0))
                                .right(px(3.0))
                                .size(px(24.0))
                                .flex()
                                .items_center()
                                .justify_center()
                                .rounded(px(999.0))
                                .bg(t.fg)
                                .text_color(t.bg)
                                .text_size(px(13.0))
                                .cursor_pointer()
                                .on_click(cx.listener(move |this, _, _, cx| {
                                    cx.stop_propagation();
                                    this.draft(cx).update(cx, |d, cx| d.remove_context(ix, cx));
                                }))
                                .child("×"),
                        )
                    })
                    .into_any_element(),
            );
        }

        if plates.is_empty() {
            return None;
        }
        let count = plates.len();
        Some(
            section(t, "Images", Some(count), None)
                .child(div().flex().flex_wrap().gap(px(10.0)).children(plates))
                .into_any_element(),
        )
    }

    /// Related notes — older notes related to this one. A note due for recall
    /// arrives veiled; anything else peeks open in place.
    fn render_echoes_section(
        &mut self,
        t: &SetonTheme,
        m: &MarginModel,
        _window: &mut Window,
        cx: &mut Context<Self>,
    ) -> Option<AnyElement> {
        if m.echoes.is_empty() {
            return None;
        }
        let peeked = self.peeked_echo.clone();
        let recalling = self.active_recall_id.clone();
        let cards: Vec<AnyElement> = m
            .echoes
            .iter()
            .enumerate()
            .map(|(ix, echo)| {
                if let Some(grade) = m.revealed.get(&echo.id) {
                    return self.render_revealed_echo(t, ix, echo, grade, cx);
                }
                if echo.is_due {
                    let state = if recalling.as_deref() == Some(echo.id.as_str()) {
                        VeilState::Recalling
                    } else if m.grading.contains(&echo.id) {
                        VeilState::Checking
                    } else {
                        VeilState::Idle
                    };
                    return self.render_veiled_echo(t, ix, echo, state, cx);
                }
                let open = peeked.as_deref() == Some(echo.id.as_str());
                self.render_open_echo(t, ix, echo, open, cx)
            })
            .collect();

        Some(
            section(t, "Related notes", Some(m.echoes.len()), None)
                .child(div().flex().flex_col().gap(px(8.0)).children(cards))
                .into_any_element(),
        )
    }

    /// A past note due for recall: its words are pressed out of sight under
    /// faint ink bars until the writer recalls it or chooses to reveal it.
    fn render_veiled_echo(
        &mut self,
        t: &SetonTheme,
        ix: usize,
        echo: &ResonantEcho,
        state: VeilState,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let (recall_id, reveal_id) = (echo.id.clone(), echo.id.clone());

        let bars = div().flex().flex_col().gap(px(7.0)).py(px(2.0)).children(
            [0.92, 0.78, 0.54].into_iter().map(|w| {
                div()
                    .w(relative(w))
                    .h(px(7.0))
                    .rounded(px(2.0))
                    .bg(t.fg.opacity(0.12))
            }),
        );

        let actions: AnyElement =
            match state {
                VeilState::Recalling => div()
                    .flex()
                    .flex_col()
                    .gap(px(6.0))
                    .child(
                        div().border_b_1().border_color(t.rule).pb(px(2.0)).child(
                            Input::new(&self.recall_input)
                                .appearance(false)
                                .text_size(t.small_size)
                                .p_0(),
                        ),
                    )
                    .child(
                        div()
                            .flex()
                            .justify_end()
                            .gap(px(2.0))
                            .child(ghost_button(t, ("recall-reveal", ix), "Reveal").on_click(
                                cx.listener(move |this, _, window, cx| {
                                    cx.stop_propagation();
                                    this.reveal_recall(reveal_id.clone(), window, cx);
                                }),
                            ))
                            .child(
                                ghost_button(t, ("recall-check", ix), "Check ↵")
                                    .text_color(t.fg)
                                    .on_click(cx.listener(|this, _, window, cx| {
                                        cx.stop_propagation();
                                        this.submit_active_recall(window, cx);
                                    })),
                            ),
                    )
                    .into_any_element(),
                VeilState::Checking => meta(t)
                    .text_color(t.muted)
                    .child("Checking…")
                    .into_any_element(),
                VeilState::Idle => {
                    div()
                        .flex()
                        .gap(px(2.0))
                        .ml(px(-8.0))
                        .child(ghost_button(t, ("recall-start", ix), "Recall").on_click(
                            cx.listener(move |this, _, window, cx| {
                                cx.stop_propagation();
                                this.start_recall(recall_id.clone(), window, cx);
                            }),
                        ))
                        .child(ghost_button(t, ("recall-reveal", ix), "Reveal").on_click(
                            cx.listener(move |this, _, window, cx| {
                                cx.stop_propagation();
                                this.reveal_recall(reveal_id.clone(), window, cx);
                            }),
                        ))
                        .into_any_element()
                }
            };

        echo_card(t, ("echo", ix))
            .border_color(if state == VeilState::Recalling {
                t.rule
            } else {
                t.hairline
            })
            .child(echo_cue(t, echo))
            .child(
                div()
                    .text_size(t.small_size)
                    .text_color(t.ink_soft)
                    .child("You wrote about this"),
            )
            .child(bars)
            .child(actions)
            .into_any_element()
    }

    /// After a recall or reveal: the note's sentences in ink as dark as they
    /// were remembered — what stuck reads plainly, what slipped reads pale.
    fn render_revealed_echo(
        &mut self,
        t: &SetonTheme,
        ix: usize,
        echo: &ResonantEcho,
        grade: &RecallGrade,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let mut text = String::new();
        let mut runs = Vec::new();
        for sentence in &grade.sentences {
            if !text.is_empty() {
                text.push(' ');
            }
            let start = text.len();
            text.push_str(sentence.text.trim());
            let ink = match sentence.recall_pct {
                60.. => 1.0,
                35..60 => 0.8,
                _ => 0.62,
            };
            runs.push((
                start..text.len(),
                HighlightStyle {
                    color: Some(t.fg.opacity(ink)),
                    ..Default::default()
                },
            ));
        }
        if text.is_empty() {
            text = echo.body_excerpt.clone();
        }
        let open_id = echo.id.clone();
        let accent = t.accent;

        echo_card(t, ("echo", ix))
            .border_color(t.rule)
            .child(echo_cue(t, echo))
            .child(
                div()
                    .font_family(t.prose_font.clone())
                    .text_size(t.small_size)
                    .line_height(relative(1.6))
                    .text_color(t.fg)
                    .child(StyledText::new(SharedString::from(text)).with_highlights(runs)),
            )
            .child(
                div()
                    .id(("echo-open", ix))
                    .flex()
                    .items_center()
                    .gap(px(4.0))
                    .text_size(t.small_size)
                    .text_color(t.ink_soft)
                    .cursor_pointer()
                    .hover(move |s| s.text_color(accent))
                    .on_click(cx.listener(move |this, _, window, cx| {
                        cx.stop_propagation();
                        this.peeked_echo = None;
                        this.open_note(open_id.clone(), window, cx);
                    }))
                    .child("Open note →"),
            )
            .into_any_element()
    }

    /// An open past note; click to peek in place.
    fn render_open_echo(
        &mut self,
        t: &SetonTheme,
        ix: usize,
        echo: &ResonantEcho,
        open: bool,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let (toggle_id, open_id) = (echo.id.clone(), echo.id.clone());
        let (hover, rule) = (t.hover, t.rule);

        let mut why: Vec<String> = echo.shared_tags.iter().map(|s| format!("#{s}")).collect();
        why.extend(echo.matched_terms.iter().map(|s| format!("“{s}”")));
        let why = why.into_iter().take(4).collect::<Vec<_>>().join("  ");

        let peek =
            open.then(|| {
                let (fg, accent) = (t.fg, t.accent);
                div()
                    .flex()
                    .flex_col()
                    .gap(px(10.0))
                    .pt(px(4.0))
                    .child(
                        div()
                            .font_family(t.prose_font.clone())
                            .text_size(t.small_size)
                            .line_height(relative(1.6))
                            .text_color(t.ink_soft)
                            .line_clamp(9)
                            .child(echo.body_excerpt.clone()),
                    )
                    .when(!echo.tags.is_empty(), |el| {
                        el.child(div().flex().flex_wrap().gap(px(6.0)).children(
                            echo.tags.iter().map(|tag| {
                                meta(t)
                                    .text_color(if echo.shared_tags.contains(tag) {
                                        t.ink_soft
                                    } else {
                                        t.muted
                                    })
                                    .child(format!("#{tag}"))
                            }),
                        ))
                    })
                    .child(
                        div()
                            .id(("echo-open", ix))
                            .flex()
                            .items_center()
                            .gap(px(4.0))
                            .text_size(t.small_size)
                            .text_color(t.ink_soft)
                            .cursor_pointer()
                            .hover(move |s| s.text_color(accent))
                            .on_click(cx.listener(move |this, _, window, cx| {
                                cx.stop_propagation();
                                this.peeked_echo = None;
                                this.open_note(open_id.clone(), window, cx);
                            }))
                            .child(div().text_color(fg).child("Open note"))
                            .child("→"),
                    )
            });

        echo_card(t, ("echo", ix))
            .cursor_pointer()
            .map(|el| {
                if open {
                    el.border_color(rule).bg(t.raised)
                } else {
                    el.border_color(t.hairline)
                        .hover(move |s| s.bg(hover).border_color(rule))
                }
            })
            .on_click(cx.listener(move |this, _, _, cx| {
                this.toggle_peek_echo(toggle_id.clone(), cx);
            }))
            .child(
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .gap(px(8.0))
                    .child(
                        div().flex().items_center().gap(px(8.0)).min_w_0().child(
                            meta(t)
                                .flex_none()
                                .text_color(t.muted)
                                .child(format_history_timestamp(&echo.updated_at)),
                        ),
                    )
                    .child(meta(t).flex_none().text_color(t.muted).child(if open {
                        "−"
                    } else {
                        "+"
                    })),
            )
            .child(
                div()
                    .font_family(t.prose_font.clone())
                    .text_size(t.small_size)
                    .line_height(relative(1.45))
                    .text_color(if open { t.fg } else { t.ink_soft })
                    .line_clamp(2)
                    .child(echo.preview.clone()),
            )
            .when(!why.is_empty() && !open, |el| {
                el.child(meta(t).text_color(t.muted).truncate().child(why))
            })
            .children(peek)
            .into_any_element()
    }
}

/// Where a veiled recall card stands.
#[derive(Clone, Copy, PartialEq, Eq)]
enum VeilState {
    Idle,
    Recalling,
    Checking,
}

/// The shared frame of a past-note card, matching the link cards.
fn echo_card(t: &SetonTheme, id: impl Into<gpui::ElementId>) -> gpui::Stateful<Div> {
    div()
        .id(id.into())
        .flex()
        .flex_col()
        .gap(px(6.0))
        .px(px(11.0))
        .py(px(9.0))
        .border_1()
        .rounded(t.radius_sm)
}

/// Date and, when known, the source — the cue that jogs memory.
fn echo_cue(t: &SetonTheme, echo: &ResonantEcho) -> Div {
    div()
        .flex()
        .items_center()
        .gap(px(6.0))
        .min_w_0()
        .child(
            meta(t)
                .flex_none()
                .text_color(t.muted)
                .child(format_history_timestamp(&echo.updated_at)),
        )
        .when_some(echo.source_label.clone(), |el, source| {
            el.child(meta(t).flex_none().text_color(t.muted).child("·"))
                .child(
                    meta(t)
                        .min_w_0()
                        .truncate()
                        .text_color(t.muted)
                        .child(source),
                )
        })
}

/// A margin section: title, count, and any controls that act on it.
fn section(
    t: &SetonTheme,
    title: &'static str,
    count: Option<usize>,
    controls: Option<Div>,
) -> Div {
    div()
        .flex()
        .flex_col()
        .gap(px(8.0))
        .px(px(MARGIN_PAD))
        .child(
            div()
                .flex()
                .items_center()
                .justify_between()
                .h(px(26.0))
                .child(
                    div()
                        .flex()
                        .items_center()
                        .gap(px(6.0))
                        .child(meta(t).text_color(t.ink_soft).child(title))
                        .when_some(count, |el, n| el.child(meta(t).child(n.to_string()))),
                )
                .children(controls),
        )
}
