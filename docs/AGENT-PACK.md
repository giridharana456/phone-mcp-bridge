
## Pack 4 — MuseDive UI/UX on the main screen (v0.2.1)

- Palette and card language ported from the MuseDive fork (`ui/theme/Palette.kt`, `MuseDiveTheme.kt`): Paper
  (#E4E4E1 / #EFEFEC / #F7F7F5, ink #111111, hero #FF5B14) and Violet (#E9E3FF / #F2EEFF, #5B4BE0), with the
  theme chip in the header (persisted as `theme`).
- Main screen rebuilt as three rounded cards (Connection, Accessibility, Comfort) with pill buttons, a live
  status pill (green connected+accessibility on, amber working/connected, red offline) and a secondary detail footer.
- Floating bubble already uses the same palette and edge-snap as MuseChatBubble.
