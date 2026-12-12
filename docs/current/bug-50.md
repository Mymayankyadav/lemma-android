## Browser bottom row above the gesture bar (bug #50)

With targetSdk 36, Android draws `BrowserActivity` edge to edge. The browser shell padded itself for the gesture bar, but the session pane below it ("Watch with Claude", "Let Claude drive" and the notifications line) was drawn under the bar.

The root layout now applies the navigation-bar inset as bottom padding and passes the shell insets without that part, so the shell no longer leaves a gap above the pane. The keyboard inset passed on is reduced by the same amount. `BrowserEntryInstrumentation` checks that the pane ends above the gesture bar.
