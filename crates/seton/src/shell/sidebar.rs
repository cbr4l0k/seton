//! The index rail: wordmark, search, the note list and the selection bar.

use std::ops::Range;
use std::time::Duration;

use gpui::prelude::FluentBuilder;
use gpui::{
    Animation, AnimationExt, AnyElement, Context, Div, HighlightStyle, InteractiveElement,
    IntoElement, ParentElement, SharedString, Stateful, StatefulInteractiveElement, Styled,
    StyledText, Window, div, ease_out_quint, px,
};
use gpui_component::input::Input;
use seton_core::logic::format::format_history_timestamp;
use seton_core::{HighlightedText, RailSource, RecentNote, slot_label};

use super::calendar::day_caption;
use super::widgets::{
    check_box, eyebrow, ghost_button, kbd, meta, mod_key, plain_tip, shortcut, tip,
};
use super::{SetonShell, SidebarTab};
use crate::actions::{ToggleCalendar, ToggleGraph, ToggleSettings, ToggleSidebar};
use crate::state::workspace::ActivePane;
use crate::theme::SetonTheme;

/// What a list row needs, regardless of whether it came from recents, a tag
/// filter or a full-text search.
struct Row {
    id: String,
    preview: HighlightedText,
    date: String,
    tags: Vec<HighlightedText>,
    /// Marked with a dot, except where every row would carry one.
    unreviewed: bool,
}

/// Rows for a plain note list; `by_created` dates rows by creation so they agree
/// with the selected calendar day, otherwise by last edit.
fn note_rows(notes: &[RecentNote], by_created: bool) -> Vec<Row> {
    notes
        .iter()
        .map(|n| Row {
            id: n.id.clone(),
            preview: HighlightedText::plain(n.preview.clone()),
            date: format_history_timestamp(if by_created {
                &n.created_at
            } else {
                &n.updated_at
            }),
            tags: n
                .text_context_labels
                .iter()
                .map(HighlightedText::plain)
                .collect(),
            unreviewed: !n.reviewed,
        })
        .collect()
}

/// A list caption with an optional control at its right edge.
fn caption_row(caption: Div, control: Option<Stateful<Div>>, t: &SetonTheme) -> AnyElement {
    div()
        .flex()
        .items_center()
        .justify_between()
        .min_h(px(26.0))
        .child(caption)
        .children(control.map(|c| c.mr(px(-8.0)).text_size(t.meta_size)))
        .into_any_element()
}

/// Quick-open keycap shown on the first ten rows while the primary modifier
/// is held: a small digit with a heavier bottom edge, like a real key.
fn slot_badge(t: &SetonTheme, label: char, ix: usize, is_active: bool) -> impl IntoElement {
    let (fg, edge, fill) = if is_active {
        (t.fg, t.ink_soft, t.raised)
    } else {
        (t.ink_soft, t.rule, t.raised)
    };
    div()
        .flex()
        .flex_none()
        .items_center()
        .justify_center()
        .size(px(18.0))
        .rounded(px(4.0))
        .border_1()
        .border_b_2()
        .border_color(edge)
        .bg(fill)
        .text_size(px(11.0))
        .line_height(px(13.0))
        .text_color(fg)
        .child(label.to_string())
        .with_animation(
            SharedString::from(format!("slot-badge-{ix}")),
            Animation::new(Duration::from_millis(90 + 12 * ix as u64))
                .with_easing(ease_out_quint()),
            |el, delta| el.opacity(delta),
        )
}

fn highlighted(t: &SetonTheme, text: &HighlightedText) -> StyledText {
    let style = HighlightStyle {
        background_color: Some(t.mark),
        color: Some(t.mark_fg),
        ..Default::default()
    };
    let runs: Vec<(Range<usize>, HighlightStyle)> = text
        .highlights
        .iter()
        .cloned()
        .map(|r| (r, style))
        .collect();
    StyledText::new(SharedString::from(text.text.clone())).with_highlights(runs)
}

impl SetonShell {
    pub(super) fn render_sidebar(
        &mut self,
        _window: &mut Window,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        let t = SetonTheme::get(cx).clone();
        let ws = self.workspace.read(cx);
        let pane = ws.active_pane;
        let library = ws.library.read(cx);
        let selection = ws.selection.read(cx);
        let editing = ws.draft.read(cx).editing_note_id().map(str::to_string);

        let query = library.query().trim().to_string();
        let filter = library.active_filter_labels().to_vec();
        let day = library.day_filter();
        let source = library.rail_source();
        let searching = source == RailSource::Search;

        // Same source and order as `Library::rail_note_ids`, so the badges
        // and `Ctrl+1..0` always point at the row they sit on.
        let rows: Vec<Row> = match source {
            RailSource::Search => library
                .search_results()
                .iter()
                .map(|hit| Row {
                    id: hit.id.clone(),
                    preview: hit.preview.clone(),
                    date: format_history_timestamp(&hit.updated_at),
                    tags: if hit.matched_tags.is_empty() {
                        hit.text_context_labels
                            .iter()
                            .map(HighlightedText::plain)
                            .collect()
                    } else {
                        hit.matched_tags.iter().map(|m| m.text.clone()).collect()
                    },
                    unreviewed: !hit.reviewed,
                })
                .collect(),
            RailSource::Day => note_rows(library.day_notes(), true),
            RailSource::Tag => note_rows(library.filtered_notes(), false),
            RailSource::Unreviewed => note_rows(library.unreviewed_notes(), true)
                .into_iter()
                .map(|row| Row {
                    unreviewed: false,
                    ..row
                })
                .collect(),
            RailSource::Recent => note_rows(library.recent(), false),
        };

        let keyboard_index = library.rail_highlight();
        let slot_hints = self.slot_hints;
        let any_selected = !selection.is_empty();
        let selected_count = selection.selected_note_count();
        let selected: Vec<bool> = rows
            .iter()
            .map(|r| selection.is_note_selected(&r.id))
            .collect();
        let filter_loading = library.is_filter_loading();
        let tag_total = library.editable_text_contexts().len();
        let tags_tab = self.sidebar_tab == SidebarTab::Tags;
        let tags: Vec<(String, String, i64)> = if tags_tab {
            let q = query.to_lowercase();
            library
                .editable_text_contexts()
                .iter()
                .filter(|c| q.is_empty() || c.normalized_label.contains(&q))
                .map(|c| (c.id.clone(), c.label.clone(), c.use_count))
                .collect()
        } else {
            Vec::new()
        };
        let matching = library.filtered_notes().len();
        let unreviewed = library.unreviewed_count();

        // ── list caption ────────────────────────────────────────────────
        let caption: AnyElement = match (source, day) {
            (RailSource::Search, _) => eyebrow(
                &t,
                match rows.len() {
                    0 => format!("Nothing matches “{query}”"),
                    1 => "1 match".to_string(),
                    n => format!("{n} matches"),
                },
            )
            .into_any_element(),
            (RailSource::Day, Some(day)) => {
                let day_loading = library.is_day_loading();
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .gap(px(8.0))
                    .child(
                        div()
                            .flex()
                            .gap(px(4.0))
                            .items_center()
                            .child(meta(&t).text_color(t.ink_soft).child(day_caption(
                                day,
                                rows.len(),
                                library.day_total(),
                            )))
                            .when(day_loading, |el| el.child(eyebrow(&t, "…")))
                            .when(!day_loading && rows.is_empty(), |el| {
                                el.child(eyebrow(&t, "· 0 notes"))
                            }),
                    )
                    .child(
                        ghost_button(&t, "clear-day", "Clear")
                            .text_size(t.meta_size)
                            .on_click(cx.listener(|this, _, _, cx| {
                                this.calendar(cx).update(cx, |c, cx| c.select(None, cx));
                            })),
                    )
                    .into_any_element()
            }
            // The active tags themselves sit in the pill strip above.
            (RailSource::Tag, _) => eyebrow(
                &t,
                if filter_loading {
                    "…".to_string()
                } else {
                    match rows.len() {
                        0 => "No matching notes".to_string(),
                        1 => "1 note".to_string(),
                        n => format!("{n} notes"),
                    }
                },
            )
            .into_any_element(),
            (RailSource::Unreviewed, _) => caption_row(
                eyebrow(
                    &t,
                    match unreviewed {
                        0 => "Everything is reviewed".to_string(),
                        n => format!("{n} unreviewed"),
                    },
                ),
                Some(
                    ghost_button(&t, "show-recent", "Show recent").on_click(cx.listener(
                        |this, _, _, cx| {
                            this.library(cx)
                                .update(cx, |l, cx| l.set_unreviewed_only(false, cx));
                        },
                    )),
                ),
                &t,
            ),
            _ => caption_row(
                eyebrow(
                    &t,
                    if rows.is_empty() {
                        "No notes yet"
                    } else {
                        "Recent"
                    },
                ),
                (unreviewed > 0).then(|| {
                    ghost_button(&t, "show-unreviewed", "Unreviewed")
                        .child(meta(&t).child(unreviewed.to_string()))
                        .tooltip(plain_tip("Notes no agent has tagged yet"))
                        .on_click(cx.listener(|this, _, _, cx| {
                            this.library(cx)
                                .update(cx, |l, cx| l.set_unreviewed_only(true, cx));
                        }))
                }),
                &t,
            ),
        };

        // ── rows ────────────────────────────────────────────────────────
        let mut list = div()
            .id("note-list")
            .track_scroll(&self.rail_scroll)
            .flex()
            .flex_col()
            .flex_1()
            .min_h_0()
            .overflow_y_scroll()
            .px(px(8.0))
            .pb(px(12.0))
            .gap(px(1.0));

        for (ix, row) in rows.into_iter().enumerate() {
            let is_active = editing.as_deref() == Some(row.id.as_str());
            let is_keyboard = keyboard_index == Some(ix);
            let is_selected = selected[ix];
            let armed = self.pending_delete.as_deref() == Some(row.id.as_str());
            let slot = slot_hints.then(|| slot_label(ix)).flatten();
            list = list.child(self.render_row(
                &t,
                row,
                ix,
                slot,
                is_active,
                is_keyboard,
                is_selected,
                any_selected,
                armed,
                cx,
            ));
        }

        if searching && selected.is_empty() {
            list = list.child(
                div()
                    .px(px(10.0))
                    .py(px(14.0))
                    .text_size(t.small_size)
                    .text_color(t.muted)
                    .child("Try fewer words, or a tag name."),
            );
        }

        // ── footer ──────────────────────────────────────────────────────
        let footer = if slot_hints && !selected.is_empty() && !any_selected {
            // Holding the modifier: say what the badges do.
            div()
                .flex()
                .items_center()
                .justify_between()
                .px(px(18.0))
                .py(px(10.0))
                .border_t_1()
                .border_color(t.hairline)
                .child(
                    div()
                        .py(px(4.0))
                        .text_size(t.small_size)
                        .text_color(t.fg)
                        .child("Open note"),
                )
                .child(kbd(&t, format!("{} 1 … 0", mod_key())))
        } else if any_selected {
            div()
                .flex()
                .items_center()
                .justify_between()
                .gap(px(8.0))
                .px(px(18.0))
                .py(px(10.0))
                .border_t_1()
                .border_color(t.hairline)
                .bg(t.accent_soft)
                .child(
                    meta(&t)
                        .text_color(t.fg)
                        .child(format!("{selected_count} selected")),
                )
                .child(
                    div()
                        .flex()
                        .gap(px(4.0))
                        .child(
                            ghost_button(&t, "selection-clear", "Clear").on_click(cx.listener(
                                |this, _, _, cx| {
                                    this.selection(cx).update(cx, |s, cx| s.clear(cx));
                                },
                            )),
                        )
                        .child(
                            ghost_button(&t, "selection-export", "Export .md")
                                .text_color(t.fg)
                                .on_click(cx.listener(|this, _, _, cx| {
                                    this.selection(cx).update(cx, |s, cx| s.export_selected(cx));
                                })),
                        ),
                )
        } else {
            div()
                .flex()
                .items_center()
                .justify_between()
                .px(px(18.0))
                .py(px(10.0))
                .border_t_1()
                .border_color(t.hairline)
                .child(
                    ghost_button(&t, "hide-rail", "Hide notes")
                        .ml(px(-8.0))
                        .tooltip(tip("Hide notes", ToggleSidebar, "Workspace"))
                        .on_click(cx.listener(|this, _, window, cx| {
                            this.on_toggle_sidebar(&ToggleSidebar, window, cx);
                        })),
                )
        };

        let filter_strip = if filter.is_empty() {
            None
        } else {
            Some(self.render_filter_strip(&t, &filter, cx))
        };
        let tags_view = if tags_tab {
            Some(self.render_sidebar_tags(&t, tags, &filter, matching, filter_loading, &query, cx))
        } else {
            None
        };

        let map_active = pane == ActivePane::Graph;
        let calendar_active = pane == ActivePane::Calendar;

        div()
            .flex()
            .flex_col()
            .flex_none()
            .w(t.sidebar_width)
            .h_full()
            .bg(t.sidebar)
            .border_r_1()
            .border_color(t.hairline)
            // Wordmark + view switches.
            .child(
                div()
                    .flex()
                    .items_center()
                    .justify_between()
                    .px(px(18.0))
                    .pt(px(18.0))
                    .pb(px(12.0))
                    .child(
                        div()
                            .flex()
                            .text_size(px(16.0))
                            .font_weight(gpui::FontWeight::SEMIBOLD)
                            .text_color(t.fg)
                            .child("Seton"),
                    )
                    .child(
                        div()
                            .flex()
                            .gap(px(2.0))
                            .child(
                                ghost_button(&t, "nav-map", "Map")
                                    .when(map_active, |el| el.bg(t.accent_soft).text_color(t.fg))
                                    .tooltip(tip("Tag map", ToggleGraph, "Workspace"))
                                    .on_click(cx.listener(|this, _, window, cx| {
                                        this.on_toggle_graph(&ToggleGraph, window, cx);
                                    })),
                            )
                            .child(
                                ghost_button(&t, "nav-calendar", "Calendar")
                                    .when(calendar_active, |el| {
                                        el.bg(t.accent_soft).text_color(t.fg)
                                    })
                                    .tooltip(tip("Calendar", ToggleCalendar, "Workspace"))
                                    .on_click(cx.listener(|this, _, window, cx| {
                                        this.on_toggle_calendar(&ToggleCalendar, window, cx);
                                    })),
                            )
                            .child(
                                ghost_button(&t, "nav-settings", "Settings")
                                    .when(self.settings_open, |el| {
                                        el.bg(t.accent_soft).text_color(t.fg)
                                    })
                                    .tooltip(tip("Settings", ToggleSettings, "Workspace"))
                                    .on_click(cx.listener(|this, _, window, cx| {
                                        this.on_toggle_settings(&ToggleSettings, window, cx);
                                    })),
                            ),
                    ),
            )
            // Search.
            .child(
                div().key_context("Search").px(px(14.0)).pb(px(14.0)).child(
                    Input::new(&self.search_input)
                        .cleanable(true)
                        .prefix(meta(&t).text_color(t.muted).child("⌕"))
                        .when(!searching, |el| el.suffix(kbd(&t, shortcut("K"))))
                        .bg(t.bg)
                        .text_size(t.small_size),
                ),
            )
            .child(self.render_sidebar_tab_switch(&t, tag_total, cx))
            .children(filter_strip)
            .map(|el| match tags_view {
                Some(view) => el.child(view),
                None => el
                    .child(div().px(px(18.0)).pb(px(6.0)).child(caption))
                    .child(list),
            })
            .child(footer)
    }

    /// `Notes | Tags (N)`: a hairline-framed segmented switch under search.
    fn render_sidebar_tab_switch(
        &self,
        t: &SetonTheme,
        tag_total: usize,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let current = self.sidebar_tab;
        let segment =
            |id: &'static str, tab: SidebarTab, label: &'static str, count: Option<usize>| {
                let active = current == tab;
                let fg = t.fg;
                div()
                    .id(id)
                    .flex()
                    .flex_1()
                    .items_center()
                    .justify_center()
                    .gap(px(6.0))
                    .h(px(24.0))
                    .rounded(px(5.0))
                    .text_size(t.small_size)
                    .cursor_pointer()
                    .map(|el| {
                        if active {
                            el.bg(t.bg)
                                .border_1()
                                .border_color(t.hairline)
                                .text_color(t.fg)
                        } else {
                            el.text_color(t.muted).hover(move |s| s.text_color(fg))
                        }
                    })
                    .child(label)
                    .when_some(count, |el, n| {
                        el.child(meta(t).text_color(t.muted).child(n.to_string()))
                    })
                    .on_click(cx.listener(move |this, _, _, cx| {
                        this.sidebar_tab = tab;
                        this.sidebar_tag_renaming = None;
                        this.sidebar_tag_pending_delete = None;
                        cx.notify();
                    }))
            };
        div()
            .px(px(14.0))
            .pb(px(10.0))
            .child(
                div()
                    .flex()
                    .gap(px(2.0))
                    .p(px(2.0))
                    .rounded(px(7.0))
                    .bg(t.hover)
                    .child(segment("rail-tab-notes", SidebarTab::Notes, "Notes", None))
                    .child(segment(
                        "rail-tab-tags",
                        SidebarTab::Tags,
                        "Tags",
                        Some(tag_total),
                    )),
            )
            .into_any_element()
    }

    /// Active AND-filter tags as removable pills, plus `Clear`.
    fn render_filter_strip(
        &self,
        t: &SetonTheme,
        filter: &[String],
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let danger = t.danger;
        div()
            .flex()
            .flex_wrap()
            .items_center()
            .gap(px(4.0))
            .px(px(14.0))
            .pb(px(10.0))
            .children(filter.iter().enumerate().map(|(ix, label)| {
                let remove = label.clone();
                div()
                    .flex()
                    .flex_none()
                    .items_center()
                    .h(px(24.0))
                    .pl(px(9.0))
                    .rounded(px(999.0))
                    .bg(t.accent_soft)
                    .text_size(t.small_size)
                    .text_color(t.fg)
                    .child(format!("#{label}"))
                    .child(
                        div()
                            .id(("filter-pill-x", ix))
                            .flex()
                            .items_center()
                            .justify_center()
                            .size(px(24.0))
                            .rounded(px(999.0))
                            .text_color(t.ink_soft)
                            .cursor_pointer()
                            .hover(move |s| s.text_color(danger))
                            .on_click(cx.listener(move |this, _, window, cx| {
                                this.toggle_filter_tag(remove.clone(), window, cx);
                            }))
                            .child("×"),
                    )
            }))
            .child(
                ghost_button(t, "clear-filter", "Clear")
                    .text_size(t.meta_size)
                    .on_click(cx.listener(|this, _, _, cx| {
                        this.graph(cx).update(cx, |g, cx| g.clear_filter(cx));
                    })),
            )
            .into_any_element()
    }

    /// The Tags tab: every tag in the vault, one click to filter by it,
    /// hover to rename/merge or delete.
    #[allow(clippy::too_many_arguments)]
    fn render_sidebar_tags(
        &self,
        t: &SetonTheme,
        tags: Vec<(String, String, i64)>,
        filter: &[String],
        matching: usize,
        loading: bool,
        query: &str,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let banner = (!filter.is_empty()).then(|| {
            let hover = t.hover;
            div()
                .id("tags-view-matching")
                .flex()
                .items_center()
                .justify_between()
                .mx(px(14.0))
                .mb(px(8.0))
                .px(px(10.0))
                .h(px(28.0))
                .rounded(t.radius_sm)
                .border_1()
                .border_color(t.hairline)
                .text_size(t.small_size)
                .text_color(t.fg)
                .cursor_pointer()
                .hover(move |s| s.bg(hover))
                .on_click(cx.listener(|this, _, _, cx| {
                    this.sidebar_tab = SidebarTab::Notes;
                    cx.notify();
                }))
                .child(if loading {
                    "Finding notes…".to_string()
                } else {
                    match matching {
                        1 => "View 1 matching note".to_string(),
                        n => format!("View {n} matching notes"),
                    }
                })
                .child("→")
        });

        let mut list = div()
            .id("sidebar-tags")
            .track_scroll(&self.sidebar_tags_scroll)
            .flex()
            .flex_col()
            .flex_1()
            .min_h_0()
            .overflow_y_scroll()
            .px(px(8.0))
            .pb(px(12.0))
            .gap(px(1.0));

        if tags.is_empty() {
            list = list.child(
                div()
                    .px(px(10.0))
                    .py(px(14.0))
                    .text_size(t.small_size)
                    .text_color(t.muted)
                    .child(if query.is_empty() {
                        "No tags yet".to_string()
                    } else {
                        format!("No tag matches “{query}”")
                    }),
            );
        }

        for (ix, (id, label, count)) in tags.into_iter().enumerate() {
            let active = filter.iter().any(|f| f.eq_ignore_ascii_case(&label));
            if self.sidebar_tag_renaming.as_deref() == Some(id.as_str()) {
                list = list.child(
                    div()
                        .flex()
                        .flex_col()
                        .gap(px(4.0))
                        .px(px(10.0))
                        .py(px(6.0))
                        .rounded(t.radius)
                        .bg(t.bg)
                        .border_1()
                        .border_color(t.accent)
                        .child(
                            div()
                                .flex()
                                .items_center()
                                .gap(px(6.0))
                                .child(div().text_color(t.muted).child("#"))
                                .child(
                                    div().flex_1().min_w_0().child(
                                        Input::new(&self.sidebar_tag_rename_input)
                                            .appearance(false)
                                            .px_0()
                                            .text_size(t.small_size),
                                    ),
                                ),
                        )
                        .child(
                            meta(t)
                                .text_color(t.muted)
                                .child("↵ save · type an existing name to merge"),
                        ),
                );
                continue;
            }
            list = list.child(self.render_sidebar_tag_row(t, ix, id, label, count, active, cx));
        }

        div()
            .flex()
            .flex_col()
            .flex_1()
            .min_h_0()
            .children(banner)
            .child(list)
            .into_any_element()
    }

    #[allow(clippy::too_many_arguments)]
    fn render_sidebar_tag_row(
        &self,
        t: &SetonTheme,
        ix: usize,
        id: String,
        label: String,
        count: i64,
        active: bool,
        cx: &mut Context<Self>,
    ) -> AnyElement {
        let group: SharedString = format!("tag-row-{id}").into();
        let armed = self.sidebar_tag_pending_delete.as_deref() == Some(id.as_str());
        let (hover_bg, fg, danger) = (t.hover, t.fg, t.danger);
        let (toggle_label, rename_id, rename_label, del_id, hover_id) =
            (label.clone(), id.clone(), label.clone(), id.clone(), id);

        div()
            .id(("sidebar-tag", ix))
            .group(group.clone())
            .relative()
            .flex()
            .items_center()
            .gap(px(10.0))
            .h(px(30.0))
            .px(px(10.0))
            .rounded(t.radius)
            .cursor_pointer()
            .text_size(t.small_size)
            .map(|el| {
                if active {
                    el.bg(t.accent_soft)
                } else {
                    el.hover(move |s| s.bg(hover_bg))
                }
            })
            .on_hover(cx.listener(move |this, hovered: &bool, _, cx| {
                if !*hovered
                    && this.sidebar_tag_pending_delete.as_deref() == Some(hover_id.as_str())
                {
                    this.sidebar_tag_pending_delete = None;
                    cx.notify();
                }
            }))
            .on_click(cx.listener(move |this, _, window, cx| {
                this.toggle_filter_tag(toggle_label.clone(), window, cx);
            }))
            .child(check_box(t, active))
            .child(
                div()
                    .flex()
                    .flex_1()
                    .min_w_0()
                    .truncate()
                    .text_color(if active { t.fg } else { t.ink_soft })
                    .child(
                        div()
                            .text_color(if active { t.ink_soft } else { t.muted })
                            .child("#"),
                    )
                    .child(label),
            )
            // Count gives way to the actions on hover.
            .child(
                meta(t)
                    .flex_none()
                    .text_color(if active { t.ink_soft } else { t.muted })
                    .when(!armed, |el| {
                        el.group_hover(group.clone(), |s| s.opacity(0.0))
                    })
                    .when(armed, |el| el.opacity(0.0))
                    .child(count.to_string()),
            )
            .child(
                div()
                    .absolute()
                    .right(px(6.0))
                    .flex()
                    .items_center()
                    .gap(px(2.0))
                    .when(!armed, |el| {
                        el.opacity(0.0)
                            .group_hover(group.clone(), |s| s.opacity(1.0))
                    })
                    .child(
                        div()
                            .id(("sidebar-tag-rename", ix))
                            .px(px(6.0))
                            .py(px(2.0))
                            .rounded(t.radius_sm)
                            .text_size(t.meta_size)
                            .text_color(t.muted)
                            .hover(move |s| s.text_color(fg).bg(hover_bg))
                            .when(armed, |el| el.invisible())
                            .on_click(cx.listener(move |this, _, window, cx| {
                                cx.stop_propagation();
                                this.start_sidebar_tag_rename(
                                    rename_id.clone(),
                                    rename_label.clone(),
                                    window,
                                    cx,
                                );
                            }))
                            .child("Rename"),
                    )
                    .child(
                        div()
                            .id(("sidebar-tag-del", ix))
                            .px(px(5.0))
                            .py(px(2.0))
                            .rounded(t.radius_sm)
                            .text_size(t.meta_size)
                            .map(|el| {
                                if armed {
                                    el.bg(danger).text_color(t.accent_fg).child("Delete?")
                                } else {
                                    el.text_color(t.muted)
                                        .hover(move |s| s.text_color(danger))
                                        .child("×")
                                }
                            })
                            .on_click(cx.listener(move |this, _, _, cx| {
                                cx.stop_propagation();
                                this.arm_or_delete_sidebar_tag(del_id.clone(), cx);
                            })),
                    ),
            )
            .into_any_element()
    }

    #[allow(clippy::too_many_arguments)]
    fn render_row(
        &self,
        t: &SetonTheme,
        row: Row,
        ix: usize,
        slot: Option<char>,
        is_active: bool,
        is_keyboard: bool,
        is_selected: bool,
        any_selected: bool,
        armed: bool,
        cx: &mut Context<Self>,
    ) -> impl IntoElement {
        let group: SharedString = format!("row-{}", row.id).into();
        let open_id = row.id.clone();
        let sel_id = row.id.clone();
        let del_id = row.id.clone();
        let hover_id = row.id.clone();
        let hover_bg = t.hover;

        let preview_text = if row.preview.text.trim().is_empty() {
            HighlightedText::plain("(empty note)")
        } else {
            row.preview.clone()
        };

        let ink = if is_active { t.ink_soft } else { t.muted };
        // Two tags fit the rail; the rest are counted, and named on hover.
        let shown_tags = row
            .tags
            .iter()
            .take(2)
            .map(|tag| {
                let mut text = tag.clone();
                text.text = format!("#{}", text.text);
                text.highlights = text
                    .highlights
                    .iter()
                    .map(|r| r.start + 1..r.end + 1)
                    .collect();
                div()
                    .min_w_0()
                    .truncate()
                    .child(highlighted(t, &text))
                    .into_any_element()
            })
            .collect::<Vec<_>>();
        let more_tags = row.tags.len().saturating_sub(2);
        let all_tags = row
            .tags
            .iter()
            .map(|tag| format!("#{}", tag.text))
            .collect::<Vec<_>>()
            .join("  ");
        let show_box = is_selected || any_selected;

        // Trailing controls share the metadata line, so the note text can start
        // flush with everything else in the rail. While the modifier is held
        // the quick-open keycap takes their place.
        let controls = match slot {
            Some(label) => slot_badge(t, label, ix, is_active).into_any_element(),
            None => div()
                .flex()
                .flex_none()
                .items_center()
                .child(
                    div()
                        .id(SharedString::from(format!("sel-{}", row.id)))
                        .flex()
                        .items_center()
                        .justify_center()
                        .size(px(24.0))
                        .when(!show_box, |el| {
                            el.opacity(0.0)
                                .group_hover(group.clone(), |s| s.opacity(1.0))
                        })
                        .tooltip(plain_tip("Select note"))
                        .on_click(cx.listener(move |this, _, _, cx| {
                            cx.stop_propagation();
                            this.selection(cx)
                                .update(cx, |s, cx| s.toggle_note(sel_id.clone(), cx));
                        }))
                        .child(check_box(t, is_selected)),
                )
                // Delete (two-step).
                .child(
                    div()
                        .id(SharedString::from(format!("del-{}", row.id)))
                        .flex()
                        .items_center()
                        .justify_center()
                        .h(px(24.0))
                        .min_w(px(24.0))
                        .rounded(t.radius_sm)
                        .text_size(t.meta_size)
                        .map(|el| {
                            if armed {
                                el.px(px(6.0))
                                    .bg(t.danger)
                                    .text_color(t.accent_fg)
                                    .child("Delete?")
                            } else {
                                el.text_color(ink)
                                    .opacity(0.0)
                                    .group_hover(group.clone(), |s| s.opacity(1.0))
                                    .hover(|s| s.text_color(t.danger))
                                    .child("×")
                            }
                        })
                        .on_click(cx.listener(move |this, _, _, cx| {
                            cx.stop_propagation();
                            this.arm_or_delete(del_id.clone(), cx);
                        })),
                )
                .into_any_element(),
        };

        div()
            .id(SharedString::from(format!("note-{}", row.id)))
            .group(group.clone())
            .flex()
            .flex_none()
            .flex_col()
            .gap(px(2.0))
            .pl(px(9.0))
            .pr(px(5.0))
            .pt(px(8.0))
            .pb(px(4.0))
            .rounded(t.radius_sm)
            // Always present, so the keyboard outline never shifts the row.
            .border_1()
            .border_color(if is_keyboard && !is_active {
                t.accent
            } else {
                gpui::transparent_black()
            })
            .cursor_pointer()
            .when(is_active, |el| el.bg(t.accent_soft))
            .when(!is_active, |el| el.hover(move |s| s.bg(hover_bg)))
            .on_hover(cx.listener(move |this, hovered: &bool, _, cx| {
                if !*hovered && this.pending_delete.as_deref() == Some(hover_id.as_str()) {
                    this.pending_delete = None;
                    cx.notify();
                }
            }))
            .on_click(cx.listener(move |this, _, window, cx| {
                this.open_note(open_id.clone(), window, cx);
            }))
            .child(
                div()
                    .pr(px(4.0))
                    .text_size(t.small_size)
                    .line_height(px(19.0))
                    .text_color(if is_active { t.fg } else { t.ink_soft })
                    .line_clamp(2)
                    .text_ellipsis()
                    .child(highlighted(t, &preview_text)),
            )
            .child(
                meta(t)
                    .flex()
                    .items_center()
                    .gap(px(8.0))
                    .h(px(24.0))
                    .text_color(ink)
                    .whitespace_nowrap()
                    .when(row.unreviewed, |el| {
                        el.child(
                            div()
                                .id(SharedString::from(format!("unreviewed-{}", row.id)))
                                .flex_none()
                                .size(px(6.0))
                                .mr(px(-2.0))
                                .rounded(px(999.0))
                                .bg(t.muted)
                                .tooltip(plain_tip("Unreviewed")),
                        )
                    })
                    .child(div().flex_none().child(row.date.clone()))
                    .child(
                        div()
                            .id(SharedString::from(format!("tags-{}", row.id)))
                            .flex()
                            .flex_1()
                            .min_w_0()
                            .gap(px(8.0))
                            .overflow_hidden()
                            .children(shown_tags)
                            .when(more_tags > 0, |el| {
                                el.child(div().flex_none().child(format!("+{more_tags}")))
                                    .tooltip(plain_tip(all_tags))
                            }),
                    )
                    .child(controls),
            )
    }
}
