# Shanbay API map — reverse-engineered

All calls go through `ShanbayPlugin` / `ShanbaySseClient` / `web/read/bridge.mjs` with Keystore-stored cookies (`Origin: https://web.shanbay.com`, `Referer: https://web.shanbay.com/`, `X-CSRFToken`).

## Auth & learning book

- Login page for `LoginActivity`: `https://web.shanbay.com/bayaccount/login?channel=translate` (Shanbay sets a guest `auth_token` before login, so `LoginActivity` probes `/bayuser/user` to avoid overwriting a valid session).

| Method | Path | Purpose |
|---|---|---|
| GET | `/bayuser/user` | Account check (`401` = session expired) |
| GET | `/wordsapp/user_material_books/current` | Current learning book (`materialbook_id`, distinct from `learning_book_id`) |
| GET | `/wordsapp/user_material_books/{id}/learning/statuses` | Today's counts |
| GET | `/wordsapp/user_material_books/{id}/learning/items/sync` | Completed item IDs |
| GET | `/wordsapp/user_material_books/{id}/learning/words/today_learning_items?type_of=NEW\|REVIEW&page=&ipp=50` | Today's words (`data` decoded via `web/read/vendor/decode.mjs`) |
| GET | `/wordsapp/user_material_books/{id}/learning/words/simple_learned_items?page=1&ipp=1` | Mastered (`太简单`) count (`total`; `finish_count` is studied count) |

## Article & wordbook

| Method | Path | Notes |
|---|---|---|
| GET | `/abc/applets/cross_learning/article` | 词文串学 match (preferred source) |
| GET | `/news/retrieve/articles?ipp=10&page=1` | Latest article list |
| GET | `/news/articles/{id}?source=1` | `<para><sent>` XML body (possibly CDATA) |
| GET | `/abc/words/senses?vocabulary_content=<word>` | `definitions.cn[]` + `audios[]` (`404` = show card without meaning) |
| GET | `/wordscollection/words?page=1&ipp=1` | Official 生词本 `total` |
| GET | `/wordscollection/words_check?vocab_ids=a&vocab_ids=b` | `objects: [{vocab_id, exists}]` |
| POST | `/wordscollection/words` | `{vocab_id, business_id: 1, ...}` (**`business_id: 1` required**, else HTTP 400) |
| DELETE | `/wordscollection/words` | `{vocab_ids: [...]}` |
| POST | `/wordscollection/words/reset` | `{vocab_ids: [...]}` — schedule today's review |

## Word highlight feed

| Method | Path | Purpose |
|---|---|---|
| GET | `/bay-translate/user/books/current` | `{learning_book_id, book_name}` |
| GET | `/bay-translate/user_vocabs?categories=…&page=&ipp=1000` | `{vocabs, covered_categories, degraded, date, page, ipp, total}` |
| GET | `/bay-translate/highlight/vocabs?page=&ipp=50` | Highlight vocab feed |

- `categories` bitmask order: `today (1)`, `wordbook (2)`, `learned (4)`, `unlearned (8)`. Highlighting must match `variants` as well as `vocab`.
- Intersect `covered_categories` across pages and check `degraded` / `date`; missing `today`/`wordbook` coverage must not mark cache as complete.
- Highlight feed totals are a subset and must **never** populate home dashboard counts (persisted counts use `countsVersion: 2`).

## Sentence SSE & quota

- `GET https://apiv3.shanbay.com/bay-translate/quota` — `{remaining_percent, reset_at}` (independent of sentence cooldowns).
- `POST https://sse.shanbay.com/bay-translate/sse/translate_sentence` — `{request_id, text, target_lang: "zh-CN"}` (`token` / `usage` / `done` / `quota_exceeded` / `error`).
- `POST https://sse.shanbay.com/bay-translate/sse/sentence_analysis` — `{request_id, text}` (`component: {type, text, label}` / `usage` / `done` / `quota_exceeded` / `error`; concatenating `component[].text` tiles input).
- Sentence bookmarks (`/bay-translate/bookmarks`, `/bookmarks/check?sentence=`, `PUT`/`DELETE /bookmarks/{id}`) exist separately from wordbook if needed later.
