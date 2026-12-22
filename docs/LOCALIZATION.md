# Localization

User-facing text lives in `app/src/main/res/values/strings.xml`. The default (source)
language is Simplified Chinese; translations go in `values-<locale>/strings.xml`.

## Rules

- **No user-facing literals in Kotlin.** Use `getString(R.string.…)` / `setTitle(R.string.…)`.
  Logs, file formats, GP/RSE keys and other non-UI text stay as plain strings.
- **Key names:** `<area>_<purpose>`, e.g. `library_sort_title`. Words reused across screens use
  `common_*` (`common_cancel`, `common_save`, …); error texts use `error_*`.
- **Variables:** use positional arguments (`%1$s`, `%2$d`), never string concatenation, so a
  translation can reorder them. Counts use `<plurals>` (Chinese only needs `other`; English
  will add `one`).
- **Labels on enums and model classes** hold `@StringRes val label: Int`, not a `String`, and are
  resolved where they are shown. Persist the enum `name`, never its label.
- **Errors:** model code without a `Context` throws `LocalizedException(R.string.…, args)`.
  Every place that shows an error calls `error.userMessage(context, R.string.error_…)` instead of
  reading `error.message`. Convert a file's display sites before its throwers.
- **Tests** assert on `R.string` lookups or view IDs, not on literal Chinese text.

## Progress

| Area | Status |
|---|---|
| Error display sites (except PDF conversion) | done |
| `LibraryHome.kt` | done |
| PDF conversion (`PdfConversionException`, `pdfRequire`) | todo |
| Remaining UI files | todo |
