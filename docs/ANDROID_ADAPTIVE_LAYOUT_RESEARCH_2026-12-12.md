# LifeLink Android adaptive layout research — 12 December 2026

## Design basis

Adapt to the **available app window in dp**, not a fixed catalogue of handset names or physical pixel resolutions. Device model names are not stable layout constraints: density, navigation mode, font scale, display cutouts, fold state, split-screen, and desktop windowing all change the usable window.

Official Android guidance:
- [Get started with adaptive apps](https://developer.android.com/develop/adaptive-apps/guides/get-started-with-adaptive-apps)
- [Use window size classes](https://developer.android.com/develop/adaptive-apps/guides/use-window-size-classes)
- [Support different display sizes](https://developer.android.com/develop/adaptive-apps/guides/support-different-display-sizes)
- [Adaptive do's and don'ts](https://developer.android.com/develop/adaptive-apps/guides/adaptive-dos-and-donts)

## Window classes and expected behavior

| Available width | Android class | Layout behavior |
| --- | --- | --- |
| below 600dp | Compact | Single-column phone layout, bottom navigation, full-width controls with safe gutters |
| 600–839dp | Medium | More breathing room; navigation rail where appropriate; avoid stretched text and buttons |
| 840–1199dp | Expanded | Two-pane/supporting-pane layouts where useful; centered readable content |
| 1200–1599dp | Large | Wider multi-pane layouts with capped text/content widths |
| 1600dp and above | Extra large | Desktop-like window; bounded content and persistent navigation |

Height is a separate constraint:
- below 480dp: compact-height behavior for landscape phones and short split windows; reduce decorative spacing, keep forms scrollable, and avoid vertically centered content that becomes unreachable with the keyboard.
- 480–899dp: normal-height behavior.
- 900dp and above: expanded vertical space; do not enlarge controls merely to fill it.

## Representative viewport test matrix

These are **dp viewport targets**, not claims about specific handset model support. Pixel dimensions vary by density; test the same dp window at multiple font scales and system-bar configurations.

| Scenario | Target window (dp) | Purpose |
| --- | ---: | --- |
| Narrow compact | 320 × 568 | Small phones, minimum horizontal space |
| Common compact | 360 × 800 | Typical portrait phone |
| Tall compact | 393 × 873 | Tall portrait phone |
| Large compact | 430 × 932 | Large phone portrait |
| Compact landscape | 640 × 360 | Landscape phone / short window |
| Wide landscape | 800 × 360 | Large phone landscape / split window |
| Medium portrait | 600 × 960 | Foldable cover / small tablet window |
| Expanded portrait | 840 × 1200 | Unfolded foldable / tablet |
| Expanded landscape | 1200 × 800 | Tablet landscape |
| Large window | 1600 × 1000 | Desktop/ChromeOS-style window |

Also exercise font scale 1.0, 1.3, and 2.0; IME open/closed; portrait-to-landscape rotation with partially completed forms; fold/unfold and split-screen resizing; RTL locale; and gesture/three-button navigation.

## Changes in this update

- Authentication reduces vertical spacing below 480dp and narrows horizontal gutters on very narrow windows; the form remains scrollable and IME-aware.
- Role selection switches to an introduction-and-options two-pane layout at expanded width and stays single-column on phones and short landscape windows.
- Profile completion is scrollable and IME-aware, with compact-height spacing instead of forced vertical centering.
- Authentication and role-selection branding use the existing LifeLink app icon resource instead of a generic heart mark.
- The fixed brand palette uses crimson and indigo in light and dark themes. Wallpaper-derived dynamic color is intentionally not applied, preventing green system palettes from leaking into the brand UI.
- The main shell already switches between bottom navigation and a navigation rail using width window classes; retain this behavior and validate it against the matrix.

## Coverage status

This matrix is a design and automated-test target, not proof that every handset has been physically tested. Emulator/device screenshot coverage still needs to run across representative windows, font scales, and IME states. Continue auditing individual screens for hard-coded widths, heights, and portrait-only assumptions.

## Follow-up research and requester-flow application

The current Android adaptive guidance reinforces three implementation rules:
1. Classify the **app window** independently by width and height. Window classes can change while the app is running because of rotation, split-screen resizing, and fold/unfold transitions.
2. Use width classes for major navigation and pane decisions; use compact height as a constraint on vertical composition. A wide landscape window is not automatically suitable for a two-pane layout when its height is compact.
3. Validate more than phones. Android's adaptive quality checklist includes square and 4:3 foldable inner displays, 8-inch and 10.5-inch tablets, and Chromebook/desktop-sized windows.

Additional official references:
- [Adaptive app quality guidelines](https://developer.android.com/develop/adaptive-apps/quality-guidelines/adaptive-app-quality)
- [Adapt layouts for mobile and different form factors](https://developer.android.com/design/ui/mobile/guides/layout-and-content/adapt-layout)
- [Compose accessibility API defaults and minimum touch targets](https://developer.android.com/develop/ui/compose/accessibility/api-defaults)

### Active Request screen rules

- Keep the two-column request summary for expanded-width windows only when available height is at least 480dp.
- For compact-height windows below 480dp, use one scrollable column even when the window is wide; reduce vertical padding and section spacing rather than shrinking interactive controls.
- Preserve the existing 12/16/24dp horizontal gutter progression and the 1,120dp content-width cap.
- Keep request lifecycle actions grouped in the scroll flow and preserve confirmation dialogs for fulfil/cancel actions.

### Accessibility and interaction checks

- Interactive targets should meet at least 48dp touch dimensions; do not solve cramped layouts by reducing hit areas.
- Reflow text and controls at larger font scales instead of clipping or truncating essential request status, facility, urgency, and action labels.
- Check TalkBack reading order after switching between single- and multi-column layouts.
- Verify keyboard/IME visibility for every editable request form and preserve user-entered values across rotation and window resizing.

### Current implementation note

The Active Request screen now applies the compact-height single-column rule and compact vertical spacing. This is a source-level implementation update; it is not evidence of emulator/device validation. The representative viewport matrix above remains to be exercised.


## Structural integrity: fixed versus transformable viewports

A viewport is a temporary constraint, not a device identity. LifeLink should use **transformable layouts**: the same screen can reflow between compact, medium, expanded, landscape, split-screen, and foldable postures without losing its meaning or current work.

### Structural invariants

- Preserve task hierarchy and semantic order when columns become rows or panes. Reflow content; do not duplicate actions or create a second competing navigation path.
- Keep critical actions reachable. When vertical space contracts, reduce decorative spacing and move content into a scroll container; do not shrink touch targets or clip form controls.
- Keep text and controls bounded on wide windows. Use readable maximum content widths and multi-pane composition instead of stretching cards, paragraphs, or buttons across desktop-sized windows.
- Keep user work outside transient layout branches. Draft values, selected step, submission state, and navigation origin must remain owned by the screen state/ViewModel or saveable state—not recreated from width/height conditions.
- Treat width and height independently. Expanded width alone does not justify a two-pane composition when height is compact; the Active Request screen keeps one scroll column below 480dp.
- Avoid device-model conditionals, hard-coded pixel dimensions, orientation locks, aspect-ratio locks, and manual configuration-change handling that prevents normal activity recreation.

### Manifest and implementation audit

The current Android manifest does not declare a fixed screen orientation, min/max aspect-ratio restriction, or resizeableActivity=false restriction. It also does not opt the main activity out of normal configuration recreation with a configChanges override. Keep this baseline: let Android deliver window/configuration changes and make Compose layouts respond to current window constraints.

### Transformability checks to add to screen reviews

For each major flow, compare the same in-progress state across these transitions:

1. Portrait phone → landscape phone → portrait again.
2. Folded cover display → unfolded inner display → folded again.
3. Full window → narrow split-screen → wide split-screen.
4. Normal font scale → 1.3× → 2.0× while the IME is open.
5. Compact single-column → expanded list/detail or supporting-pane composition.

Pass criteria: no lost draft text/selections, no reset to the first wizard step, no clipped primary action, no horizontal overflow, no duplicated navigation controls, no stretched text columns, and a sensible TalkBack order after each reflow. Automated screenshot coverage and real fold/resize interaction remain required; source-level responsiveness is not proof of device compatibility.

### Request wizard implementation

The emergency-request wizard now reads available content height and tightens only its vertical list padding and section spacing below 480dp. Its LazyColumn remains scrollable and the existing ViewModel-owned draft continues to be the source of truth. This keeps short landscape and split windows usable without introducing a separate fixed-layout version of the form.


## Donor request review and map: transformable layouts

The donor review now has two intentional compositions. On expanded windows with sufficient height, request identity/details and response/location actions occupy separate columns with a bounded overall width. On compact/medium windows—or any window below 480dp tall—the same content returns to one scrollable column. The selected request and response state remain inputs to the screen, not local layout state.

The donor request map remains map-first. Its selected-request preview becomes a compact horizontal summary in short windows so it does not consume a large fraction of the map viewport. The no-results overlay also removes secondary explanatory copy at short heights while preserving the route to Available Requests. The map itself continues to use the remaining flexible window space.

### Review-specific invariants

- The selected request ID remains the same when moving between map, request review, and the available-request list.
- Accept/decline and requester messaging remain on the review destination; the map preview only navigates to review.
- Compact height never hides the review action or changes request response state.
- Expanded columns are a presentation change only; they do not create a second review workflow.
- On narrow widths, response actions remain vertically stacked below the existing 380dp breakpoint.

### Map-specific invariants

- The map keeps the largest available flexible region; overlays must not become full-height content.
- The selected pin preview remains attached to the selected request and keeps the explicit review action.
- Short-height preview compression must retain blood type, units, urgency, facility, area/distance, and the review route.
- The mapped-request drawer remains independently scrollable and capped in height so it cannot cover the entire app window.

These implementations align with Android's canonical list-detail/supporting-pane guidance: use additional panes when the app window supports them, and return to one destination pane when it does not. State continuity during rotation, fold/unfold, and resizing remains a separate test requirement, not something proven by layout code alone.
