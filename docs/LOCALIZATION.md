# Localization

User-facing text lives in `app/src/main/res/values/strings.xml`. The default (source)
language is Simplified Chinese; translations go in `values-<locale>/strings.xml`.

| Language | Folder | How it is made |
|---|---|---|
| Simplified Chinese (source) | `values/` | written by hand |
| Taiwan Traditional Chinese | `values-zh-rTW/` | generated: `py -3 tools/make-zh-tw.py` |

After changing `values/strings.xml` (or `app_name.xml`), rerun `tools/make-zh-tw.py` (needs
`pip install opencc-python-reimplemented`). It converts with OpenCC `s2twp` plus the guitar and
app terms listed in the script (品位→格位, 工程→專案, 轨道→音軌, 应用→套用, …). Change a Taiwan
wording by adding a rule there; the generated files are overwritten on every run.

`androidResources.generateLocaleConfig` lists the languages for Android 13+'s per-app
language setting; `res/resources.properties` declares the default folder's language (zh-CN).

## Rules

- **No user-facing literals in Kotlin.** Use `getString(R.string.…)` / `setTitle(R.string.…)`.
  Logs, file formats, GP/RSE keys and other non-UI text stay as plain strings.
- **Code without a `Context`** (models, recognizers, enums, exceptions) calls
  `appString(R.string.…, args)`. `AppStrings` is initialized by `StringPageApp` and resolves in
  the current locale at call time. Never store the result in a process-wide value (an enum
  constructor argument, an `object` property, a top-level `val`): use a getter
  (`val label get() = appString(…)`) so it follows a locale change.
- **Key names:** `<area>_<purpose>`, e.g. `library_sort_title`. Words reused across screens use
  `common_*` (`common_cancel`, `common_save`, …); error texts use `error_*`. Before adding a key,
  look for an existing one with the same text and meaning.
- **Variables:** use positional arguments (`%1$s`, `%2$d`), never string concatenation, so a
  translation can reorder them. `%1$s` is the safe default: it accepts any type. Counts use
  `<plurals>` (Chinese only needs `other`; English will add `one`). Separators inside joined
  lists are resources too: `list_separator` (、) and `sentence_separator` (。).
- **Percent signs:** in a string that takes arguments write `%%`. A string with a bare `%` and no
  arguments is marked `formatted="false"` and must be read with `getString(id)` without
  arguments; the helpers (`AppStrings.get`, `userMessage`) already skip formatting when there are
  no arguments.
- **Whitespace:** aapt collapses repeated spaces and trims the ends. Wrap a value in `"…"` when
  its spacing matters (`"版本 %1$d   ·   %2$s"`).
- **Labels on enums** hold `@StringRes private val labelRes: Int` and expose
  `val label: String get() = appString(labelRes)`. Persist the enum `name`, never its label.
- **Errors:** model code throws `LocalizedException(R.string.…, args)` (or calls
  `requireLocalized`), or `require(…) { appString(R.string.…) }` where `.message` is read directly.
  Every place that shows an error calls `error.userMessage(context, R.string.error_…)`.
  PDF parsing uses `pdfRequire(condition, R.string.…, args)`, which only looks the text up when
  the check fails; keep it that way in per-element loops.
- **Recognition issues are compared as text** (`PdfTabBar.issues`). The code that creates an issue
  and the code that recognizes it must use the same key, e.g. `pdf_issue_rhythm_short`.
- **Intentional non-resource Chinese:** track-name detection data (`PdfTabTuning.bassLabel`,
  the `"吉他"` check in `PracticeToneMidi`) matches names written in score files. It is not UI text.
- **Tests** assert on `R.string` lookups or view IDs, not on literal Chinese text. Older tests
  still match literal text; they pass while the default language is the only one, and should be
  moved to `R.string` before a translation is added.

## Progress

| Area | Status |
|---|---|
| All Kotlin UI, model, PDF and RSE text | done |
| `strings.xml` (Simplified Chinese source) | done, ~1,300 entries |
| Older androidTests that match literal Chinese text | todo |
| Taiwan Traditional Chinese (`values-zh-rTW`) | done (generated) |
| English | todo |
