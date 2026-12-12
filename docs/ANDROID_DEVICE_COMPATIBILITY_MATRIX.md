# LifeLink Android display compatibility and responsive layout matrix

## Compatibility model

LifeLink does not maintain a whitelist of phone model names or fixed pixel resolutions. Android devices vary by density, font scale, system insets, split-screen size, and fold state. The app therefore adapts to the **available Compose window size in dp**. A 720 px screen can represent very different dp widths on different densities; pixel resolution alone must never select a layout.

The manifest/build configuration declares Android API 24+ compatibility. That is an install/API declaration, not proof that every OEM model has been physically tested.

## Phone-first layout thresholds

| Available window width | Presentation | Navigation |
|---|---|---|
| Below 360 dp | Extra-compact phone; 12 dp horizontal gutters, wrapping and stacked controls | Bottom bar |
| 360–599 dp | Standard compact phone; 16 dp gutters | Bottom bar |
| 600–839 dp | Wide phone / unfolded-phone compact presentation; 20 dp gutters, single-column unless a screen has a specific safe adaptive composition | Bottom bar |
| 840 dp and above | Expanded presentation; 24 dp gutters and wider content constraints | Navigation rail; two-pane layouts only where designed |

Height behavior:
- Below 480 dp: authentication screens reduce vertical spacing and remain scrollable.
- At 480 dp and above: normal vertical rhythm.
- Landscape uses the same width-based rules; content must scroll rather than clip when vertical space is limited.

## Representative validation targets

These are **test targets**, not claims that every device/resolution has been verified.

| Target | Example physical resolution | Intended coverage |
|---|---:|---|
| Narrow / older phone | 480 × 800 px | Very narrow dp width and short content |
| Compact phone | 540 × 960 px | Small-screen wrapping |
| Common HD phone | 720 × 1280 px | Density-independent compact layout |
| Tall HD phone | 720 × 1600 px | Long scrolling and bottom navigation |
| Full-HD phone | 1080 × 1920 px | Typical phone density/layout |
| Tall Full-HD phone | 1080 × 2400 px | Tall viewport and insets |
| Narrow landscape | 640 × 360 px | Short-height layout |
| Landscape phone | 800 × 360 px | Width adaptation with limited height |
| Foldable cover window | Device-dependent | Compact presentation |
| Foldable unfolded window | Device-dependent | Width-based adaptation; rail only at 840 dp |
| Tablet / large window | Device-dependent | Expanded content and navigation rail |

## Validation axes

For each representative emulator/device, record the actual window width and height in dp, density, Android API level, and model. Exercise:
- Portrait and landscape, including short-height landscape.
- Font scales 1.0, 1.3, and 2.0.
- Gesture and three-button navigation insets.
- Keyboard visible and hidden; form scrolling and focused-field visibility.
- Light and dark themes.
- RTL layout direction.
- Split-screen resizing and fold/unfold where supported.
- Touch targets, text wrapping, clipped controls, and horizontal overflow.

## Status

The shared adaptive content gutters, shell navigation threshold, and authentication-screen narrow gutters are configured by dp window size. The target matrix above describes the intended validation coverage. A target is not considered verified until an emulator or physical-device run has completed and its result is recorded.
