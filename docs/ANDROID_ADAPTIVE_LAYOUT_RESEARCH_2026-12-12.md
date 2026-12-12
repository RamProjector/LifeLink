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
