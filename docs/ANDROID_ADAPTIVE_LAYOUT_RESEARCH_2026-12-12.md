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
