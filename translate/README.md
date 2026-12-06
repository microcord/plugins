# Translate

Port of [Tyman's Translate plugin for Aliucord](https://github.com/TymanWasTaken/aliucord-plugins/tree/main/Translate).

- Long-press a message: **Translate Message** replaces its text with the translation; **Show Original**
  switches back. Server emoji, mentions and markdown still render in the translation.
- **Translate automatically** (off by default) translates other people's messages as they appear,
  one request at a time, pausing for five minutes if Google rate limits it.
- `/translate text [to] [from] [send]` translates text and sends it, or with `send: false` only shows it.
- Settings: the language messages are translated into, and automatic translation.

Uses Google Translate's free endpoint, which is rate limited.

## License

This plugin is adapted from Tyman's work and, like it, is licensed under
[CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/).
