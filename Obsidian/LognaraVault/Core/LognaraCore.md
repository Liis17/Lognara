# lognara-core

Parent: [[Index]]

## Назначение и состояние

Центральный Rust-crate `Lognara-core/`, edition 2024, MSRV 1.94. Принимает контракт [[Relay/LognaraRelay]], хранит события и предоставляет API поиска и аналитики.
Реализованы конфигурация, HTTP-приём, бинарная модель, WAL, дедупликация пачек, восстановление и JSON-представление. Реализованы материализация в Arrow/Parquet, каталог SQLite, согласованные снимки и индексы; доступны HTTP-поиск, trace lookup, статистика, retained log source discovery и графики метрик.

## Контракт

MessagePack с именованными полями + ZSTD; `CoreBatch = dropped + groups`, группа = источник + dropped + события + необязательный `agent` (SHA-256 токена агента, см. [[Relay/LognaraRelay]]).

### Идентичность узла

Source-поля не доказывают принадлежность событий агенту, поэтому каждое событие и точка метрики хранят `relay_id`/`agent_id` (nullable). Relay не доверяется: тело в WAL хранится как есть, формат WAL не менялся. `Journal::accept_for_relay` получает relay_id из Bearer relay и отклоняет пачку (400) до дедупликации, если хеш группы принадлежит агенту другого relay; неизвестный хеш (удалённый агент) принимается, чтобы relay не повторял «ядовитую» пачку вечно. Хеш чужого relay возможен только при переносе spool или токена между relay; relay повторяет любой отказ, поэтому такая пачка блокирует его очередь до ручного вмешательства. Отклонение выбрано сознательно: relay_id не хранится в WAL, и принятая пачка была бы приписана чужому агенту. Декодирование и проверка идут после дедупликации и квот. При материализации `CoreBatch::into_events_with` переводит хеш в узел по in-memory карте `Access::agent_node`, без SQLite на пачку. Неизвестный хеш, группа без `agent` (старый relay) и данные до раскатки дают null и видны только запросам без фильтра узла. Ротация токена сохраняет старый хеш в `retired_agent_tokens`, поэтому события из spool relay со старым хешем остаются за тем же агентом. В JSON событий поля `relay_id`/`agent_id` выводятся только при наличии.
Время — Unix наносекунды; `ingested_at` принадлежит агенту. Идентификаторы сохраняются без изменения.
Внешний JSON — RFC3339, UUID/hex строки. Дедупликация реализована по байтам пачки, а не отдельным LogId. Relay делит новые исходящие пачки по согласованным лимитам 64/256 MiB и сохраняет байты при повторе.

## Методы

| Метод | Назначение |
|---|---|
| `Config::from_env(): Result<Config>` | Проверяет переменные `LOGNARA_*`; секреты не печатает. |
| `Config::from_lookup(lookup): Result<Config>` | Собирает конфиг из источника значений. |
| `wire::decode(body: &[u8], limit: usize): Result<CoreBatch>` | Ограничивает распаковку и глубину MessagePack, отклоняет хвост после пачки. |
| `wire::decode_with_budget(body: &[u8], limit: usize, model_limit: usize): Result<CoreBatch>` | До serde проверяет размер модели, исключая увеличение памяти на вложенных attributes. |
| `wire_budget::validate(bytes: &[u8], budget: usize): Result<()>` | Без аллокаций проверяет MessagePack и резервирует 128 байт/узел плюс длины string/bin. |
| `Config::ingest_request_bytes(): usize` | Резерв body + две decoded capacity + модель для admission. |
| `CoreBatch::into_events(first_sequence: u64, received_at: i64): Iterator<StoredEvent>` | Объединяет источник и события, назначает внутренние номера. |
| `CoreBatch::into_events_with(first_sequence, received_at, resolve_agent): Iterator<StoredEvent>` | То же с переводом хеша агента группы в `relay_id`/`agent_id`. |
| `LogEvent::from(row: StoredEvent): LogEvent` | Преобразует бинарные поля в JSON API. |

## Зависимости

Tokio, Axum, serde/MessagePack/ZSTD; rand 0.9 для системной генерации токенов; Parquet 59.2 совместим с Arrow из DataFusion 55.1; Tantivy 0.26, SQLite через rusqlite. Зависимость на relay существует только в тестах и примерах, на agent только в сквозном тесте.

## Надёжный приём

WAL хранит одну версионированную запись на файл: заголовок, исходные сжатые байты, CRC32 и SHA-256. Запись *.tmp, fsync, rename в *.wal, fsync каталога, затем 204. Незавершённые *.tmp удаляются, повреждённые опубликованные *.wal останавливают запуск. Один writer и блокировка каталога исключают гонки. HTTP резервирует память до чтения тела.

По умолчанию ingest budget 1 GiB, model budget 256 MiB; паритет проверки с relay закреплён тестом. До 64 запросов могут ожидать или обрабатываться. После авторизации сначала резервируется место под сжатое тело, после чтения берётся слот обработки. Ожидание на каждой стадии до секунды, затем 503. Из остатка бюджета сверх полных слотов выделяются дополнительные места с учётом копии при объединении фрагментов. По умолчанию помещаются два тела и один обработчик, при минимальном бюджете только одно тело. Транспортная ошибка чтения тела даёт 503, именно превышение размера — 413. Метаданные очереди дополнительно ограничены 65536 WAL-пачками. Worker опрашивает WAL каждые 20 мс.

При фатальной ошибке журнала или материализатора обе health-проверки возвращают 503, основной процесс останавливает фоновые потоки и завершается с ошибкой. Ошибка подготовки дневного слияния серий оставляет исходники зарегистрированными и исключает день из дневного слияния до рестарта. Ошибки удаления файлов в состоянии `deleting` повторяются при следующем проходе retention, очередь восстанавливается при запуске. Ошибки фиксации замен в каталоге остаются фатальными.

| Метод | Назначение |
|---|---|
| `Wal::open(dir: &Path, next_batch: u64, next_sequence: u64): Result<Wal>` | Проверяет WAL и восстанавливает номера. |
| `Wal::append(body: &[u8], events: u64, received_at: i64): Result<Receipt>` | Долговечно публикует запись. |
| `Wal::prune(checkpoint: Position): Result<()>` | Удаляет только полностью материализованные пачки. |
| `Wal::pending_batches(): usize` | Число пачек для ограничения памяти метаданных очереди. |
| `Journal::open(config: Config): Result<Arc<Journal>>` | Захватывает core.lock, открывает Access и восстанавливает журнал. |
| `Journal::accept(body: &[u8]): Result<Receipt>` | Дедуплицирует, проверяет лимиты, подтверждает после fsync. |
| `Journal::accept_for_relay(body: &[u8], relay_id: i64): Result<Receipt>` | То же для `/v1/batches`: дополнительно отклоняет хеш агента чужого relay. |
| `~~api::router(journal: Arc<Journal>)~~ (удалён: 2026-09-29)` | Приём, health, авторизованные метрики. |

## Сегменты

Открытый сегмент хранит Arrow-батчи и Tantivy без STORED-копий. Пороги: 250000 строк / 256 MiB Arrow / 300 секунд. Снимок публикуется после commit + reload. При seal сначала долговечно записываются Parquet, индекс и meta.json, затем SQLite FULL-транзакция регистрирует сегмент, файл точек метрик, имена серий, receipts и позицию внутри пачки; после неё WAL можно удалить. Незарегистрированные каталоги при старте удаляются, данные восстанавливаются из WAL. Индекс восстанавливается из Parquet по запросу, повреждённый сегмент не скрывается.

### Слияние сегментов

При ~10 событиях/с сегмент закрывается по возрасту (~3000 строк, 288 в сутки), поэтому поток `lognara-compaction` (`Lognara-core/src/compaction.rs`) сливает закрытые сегменты одного окна `LOGNARA_SEGMENT_COMPACT_SECONDS` (по умолчанию сутки UTC) в один. Окно сегмента задаёт `max_received_at`: он не убывает по sequence, и группа всегда идёт подряд. Окно готово через `2 × LOGNARA_SEGMENT_SECONDS` после конца, без активного сегмента в нём и только после обработки его строк каталогом паттернов: иначе `next_chunk` получил бы весь слитый сегмент одним проходом. Граница группы — 2 млн строк: `next_chunk` каталога паттернов и `/v1/issues/recurrences` обрабатывают сегмент целиком в пределах своих таймаутов. Одиночный сегмент не переписывается, поздний сегмент слитого окна сливается повторно. Окно или файлы месяца метрик, слияние которых упало, пропускаются до рестарта; поток работает, пока core ready. Результат, отвергнутый материализатором, удаляется сразу, а без ответа материализатора его судьбу решает восстановление при старте. Retention удаляет слитый сегмент по последнему событию окна: начало окна живёт до одного окна дольше срока. Тот же поток сливает прошедшие месяцы файлов точек метрик (раздел «Метрики»).

Поток пишет новый каталог (Parquet ZSTD 9 потоково из источников в порядке sequence, индекс `index::build`, `meta.json`) и передаёт его материализатору по каналу, поэтому материализация и видимость логов не ждут слияния. Материализатор проверяет, что источники ещё не удалены retention (иначе снимает новый каталог), и `Catalog::replace_segments` одной транзакцией делает новый сегмент `ready`, источники `deleting`; удаление файлов ждёт освобождения снимков. Поколение курсоров не меняется: строки и их (timestamp, sequence) те же. Восстановление при старте покрывает оба сбоя существующими правилами (незарегистрированный каталог, `deleting`). Тесты: `tests/compaction.rs`, точки `segment_compact_after_parquet`/`segment_compact_after_mark` в `tests/crashes.rs`.

| Метод | Назначение |
|---|---|
| `compaction::select(closed, active, window, quiet, now, processed, max_rows): Option<Vec<Arc<DiskSegment>>>` | Подряд идущие сегменты самого старого готового окна. |
| `Catalog::replace_segments(new: &SegmentMeta, old_ids: &[String]): Result<()>` | Регистрирует слитый сегмент и переводит источники в `deleting`. |
| `PatternCatalog::compaction_limit(): Option<u64>` | Последний обработанный sequence, в том числе при повторе после ошибки. До первичного прохода слияние сегментов запрещено. |

| Метод | Назначение |
|---|---|
| `Core::open(config: Config): Result<Arc<Core>>` | Восстанавливает хранилище, запускает материализацию, потоки агрегатов `lognara-rollups` и слияния `lognara-compaction`. |
| `Core::snapshot(): Arc<Snapshot>` | Даёт согласованное представление Arrow и закрытых сегментов. |
| `Core::shutdown(): Result<()>` | Останавливает потоки агрегатов и слияния, дорабатывает WAL, закрывает открытый сегмент. |
| `Core::wake_rollups(&self): ()` | Будит поток агрегатов после запечатывания сегмента и слияния файлов точек. |
| `columns::encode(rows: &[StoredEvent]): Result<RecordBatch>` | Строит Arrow по фиксированной схеме. |
| `columns::decode(batch: &RecordBatch): Result<Vec<StoredEvent>>` | Восстанавливает события, включая attributes. |
| `columns::read_rows(path: &Path, ids: &[usize]): Result<Vec<StoredEvent>>` | Читает выбранные строки Parquet через RowSelection. |
| `columns::read_rows_with_budget(path, ids, omit_attributes, remaining): Result<Vec<StoredEvent>>` | Читает выбранные строки по одной, проверяя бюджет до разбора attributes. С `omit_attributes` слишком большие attributes заменяются отметкой с их размером. |
| `columns::charge_row(batch, row, remaining): Result<()>` | Резервирует память модели и JSON-ответа для строки Arrow/Parquet. |
| `Catalog::publish(segment, series, names, environments, checkpoint, receipts, next_ids): Result<()>` | Атомарно фиксирует сегмент, файл точек, имена серий, окружения серий и дедупликацию. |
| `IndexCache::searcher(segment: &Path, rows: usize): Result<Searcher>` | Открывает или восстанавливает индекс; LRU (по умолчанию 256), полная проверка checksum один раз за процесс и повторно после `invalidate`. |

Структура файлов: [[Core/LognaraCore-ProjectMap]].

## Поиск

`POST /v1/logs/search`: from/to RFC3339, filters с массивами значений, text (all/phrase), limit, cursor. `GET /v1/traces/{trace_id}`: те же границы, ASC, необязательные query `relay_id`/`agent_id`. Фильтры `relay_id`/`agent_id` (положительный i64, нормализуется в десятичную строку, `query::normalize_node_id`) — точные поля Tantivy и колонки Parquet; работают в search, trace, sources, histogram, group-by, summary, patterns и issues (в DataFusion — сравнение Int64-колонки). Старые сегменты без колонок читаются как null, их индекс пересобирается из Parquet при первом чтении, а фильтр узла их не возвращает. Пересборка синхронная, на пути запроса и под общим `opening` mutex: первый широкий поиск по старому периоду после обновления может упереться в query timeout, а параллельные поиски по неоткрытым сегментам ждут. Фоновой пересборки нет. Сортировка timestamp + sequence. Tantivy выдаёт ограниченный top-k каждого сегмента, глобальный буфер тоже ограничен limit+1. Полные события читаются из Arrow или выбранных строк Parquet. HMAC-курсор фиксирует watermark, параметры и поколение retention; TTL 10 минут, после рестарта 410.

Модель и JSON-ответ страницы ограничены `LOGNARA_SEARCH_MEMORY_BYTES` (128 MiB на поиск): проверка перед десериализацией каждой строки, общий бюджет всех сегментов, 503 `search result exceeds memory budget; reduce page size` при превышении без частичного ответа; по этому тексту Live в [[Dock/LognaraDock]] уменьшает страницу. Строка attributes учитывается с множителем 64, поэтому страница из 1000 событий помещается при среднем размере attributes до 2 КБ. Страница из одного события всегда читается: attributes, не помещающиеся в бюджет (от 2 МиБ JSON), заменяются отметкой `{"lognara.attributes_omitted_bytes": размер}`; 503 остаётся, только если не помещаются сами строковые поля. Search permit удерживается до завершения сериализации ответа, а при HTTP-таймауте остаётся у выполняющегося blocking task.

| Метод | Назначение |
|---|---|
| `api::router(core: Arc<Core>): Router` | Собирает приём relay, query API (логи, источники, серии) и admin API (relay, агенты, `/v1/admin/series/*`). |
| `log_sources::list(core: Arc<Core>, request: SourceRequest): Result<SourcePage, QueryError>` | Query-auth `POST /v1/logs/sources`: distinct service/server/environment по точным фильтрам из активного и закрытых retained log-сегментов; signed cursor привязан к snapshot и query, без отдельного persistent catalog. |
| `api::ingest_router(journal: Arc<Journal>): Router` | Приём relay, список его агентов, health и query-метрики. |
| `PreparedFilter::new(from, to, filters): Result<PreparedFilter>` | Проверяет диапазон и допустимые фильтры. |
| `query::search(core, request, ascending, deadline): Result<SearchResponse>` | Ищет в согласованном снимке, возвращает события и курсор. |

## Аналитика и retention

DataFusion объединяет только выбранные по времени Parquet-файлы и Arrow-батчи одного снимка. Общий GreedyMemoryPool — 1 GiB, два запроса одновременно, timeout 30 секунд. SQL извне не принимается. Histogram — 1..86400 секунд, не больше 10000 корзин, UTC floor, нули заполнены; диапазон [from,to). Group-by — одно/два разных измерения инфраструктуры, action или level, count DESC и стабильные ключи, limit 1..1000. У старых histogram/group-by фильтры общие с поиском, текст и attributes не допускаются. Новый summary принимает text и читает числовой duration_ms из JSON без миграции сегментов.

Retention смотрит max core_received_at, а при заданном `LOGNARA_RETENTION_MAX_BYTES` также удаляет самые старые закрытые сегменты, пока сумма их Parquet и индексов (`DiskSegment::sizes`) больше предела; затем исключает выбранные сегменты из новых снимков, повышает поколение курсоров, затем ждёт Arc-ссылки текущих читателей и удаляет файлы через состояние deleting. При старте незавершённое удаление продолжается. Receipts живут минимум 7 суток и пока живут строки.

| Метод | Назначение |
|---|---|
| `analytics::histogram(core, request): Result<HistogramResponse>` | Считает временные корзины через типизированные выражения DataFusion. |
| `analytics::group_by(core, request): Result<GroupResponse>` | Считает группы по разрешённым измерениям. |
| `PreparedText::new(text: &TextQuery): Result<PreparedText>` | Проверяет и токенизирует общее текстовое условие поиска/аналитики. |
| `PreparedText::matches(message: &str): bool` | Сопоставляет all/phrase с тем же tokenizer, что у Tantivy. |
| `query::search_snapshot(core, snapshot, request, ascending, deadline): Result<SearchResponse>` | Получает страницу из заданного снимка; обычный search использует тот же метод. |
| `summary::summary(core: Arc<Core>, request: SummaryRequest): Result<SummaryResponse>` | Считает согласованную сводку и необязательную первую страницу. |

`POST /v1/stats/summary`: общий Snapshot для total, stacked buckets (семь уровней), levels, top-5 ERROR services, p95 duration_ms/coverage, top-20 action groups и первой страницы DESC. Cursor страницы фиксирует тот же watermark; новый запрос создаёт новый снимок. `duration_ms` читается из старых attributes как конечное неотрицательное JSON-число; строки и отсутствие не измерены, null p95 при measured=0. Метод приблизительный t-digest с линейным масштабированием экстремальных чисел против переполнения центроидов; count action означает события. Данные сканируются потоково, агрегаты выполняются последовательно в общем DataFusion memory pool. Summary сам удерживает analytics permit; при отмене HTTP blocking-поиск удерживает свою Arc-копию permit до завершения. Контракт: [DockSummaryContract](../../../docs/DockSummaryContract.md).

## Паттерны сообщений

`pattern_identity` нормализует сообщение консервативно (v1): заменяются только UUID, IPv4/IPv6, hex-ID от 16 символов с цифрой, значения явно обозначенных ID (`id`, `*_id`, `userId`, `pid`...) и длительности с единицей или ключом `duration/elapsed/latency/took/*_ms`. Слова, числа, HTTP-статусы и коды ошибок остаются литералами, кроме подтверждённых структурных форматов (см. ниже про каталог); регистр, переносы строк и многострочность сохраняются. Идентичность: `p1_` + SHA-256 версии, environment (null отличается от пустой строки), service, level и частей шаблона. Сообщение свыше 16 KiB или с более чем 64 переменными хешируется целиком (`exact`); preview ограничен 4096 байтами, ID считается до усечения. `is_pattern_eligible` исключает встроенные `ServiceMetrics { ... }` v1/v2 до сопоставления и подсчёта долей паттернов; эти записи остаются в поиске логов. `identify` сохраняет прежнюю идентичность для потребителей индекса и проблем.

Помимо `ServiceMetrics`, предикат исключает hwagent-события с точной тройкой `service=host`, `backend=host`, `message=host metrics` до подсчёта паттернов и их долей. Этот source/message маркер не требует загружать или разбирать JSON `attributes` в проходе сканирования; обычное сообщение `host metrics` из другого сервиса остаётся паттерном. Эти записи по-прежнему доступны в поиске логов.

`pattern_id` добавлен в Tantivy-индекс как точное поле, поэтому `filters.pattern_id` работает в search/cursor; индексы старой схемы восстанавливаются из Parquet при первом чтении. В summary/histogram/group-by фильтр вычисляется UDF `log_pattern_id`. Raw Arrow/Parquet схема не менялась.

Фоновый поток `lognara-patterns` ведёт производный каталог `patterns.sqlite`: checkpoint sequence, as_of, history_from, признак полноты и lifetime first/last каждого паттерна. Он обрабатывает по одному сегменту после checkpoint и фиксирует метаданные и checkpoint одной транзакцией; повторный запуск не учитывает строки дважды. Пропуск sequence (retention до обработки) помечает историю неполной; удаление каталога вызывает rebuild по оставшимся данным без восстановления удалённой истории. При старте и после каждого удаления данных retention (рост поколения снимка), в том числе без нового приёма, записи паттернов и проблем, last которых раньше самого старого хранимого события, удаляются из памяти и SQLite: строк у них не осталось, лимиты освобождаются; `history_from` поднимается до этого события, вернувшийся паттерн или проблема снова новые. Пустое хранилище снимает все записи и сбрасывает `history_from`. Поток не занимает analytics slot пользователей. После ошибки он повторяет попытку с паузой от 1 до 60 секунд, восстанавливаясь с сохранённого checkpoint.

При достижении общего лимита записей или байтов каталог вытесняет паттерны и проблемы с самым старым last. Если исчерпаны страницы SQLite, повторяет транзакцию, освобождая по 10% записей. Изменения фиксируются вместе с checkpoint. После вытеснения `history_complete=false`, `history_from=null`, положительная новизна неизвестна. В списки входят только сохранённые ID, детали вытесненных возвращают 404. Знаменатель долей паттернов по-прежнему включает все подходящие события.

`POST /v1/patterns/search` и `POST /v1/patterns/{pattern_id}/details` считают counts, знаменатель долей, прошлое окно, корзины и значения переменных по подходящим сырым событиям диапазона до обработанного checkpoint; каталог даёт шаблон, first_seen и новизну. Старые записи `ServiceMetrics` в производном каталоге остаются на диске, но не выдаются, так как запросы повторно проверяют подходящие исходные события. Не готов каталог → 503 `pattern index is not ready`, паттерн не найден в диапазоне → 404, превышение бюджета → 503. Контракт: [DockPatternsContract](../../../docs/DockPatternsContract.md).

| Метод | Назначение |
|---|---|
| `pattern_identity::identify(environment: Option<&str>, service: &str, level: &str, message: &str): Identity` | Вычисляет pattern_id, шаблон, части и значения переменных. |
| `pattern_identity::valid_id(id: &str): bool` | Проверяет формат `p1_` + 64 lowercase hex. |
| `patterns::id_expr(): Expr` | DataFusion-выражение pattern_id для точного фильтра агрегатов. |
| `patterns::search(core: &Core, request: PatternRequest): Result<PatternResponse, QueryError>` | Список паттернов с долями, ростом, новизной и корзинами. |
| `patterns::details(core: &Core, pattern_id: &str, request: DetailsRequest): Result<DetailsResponse, QueryError>` | Top-5 значений переменных, до 3 новейших примеров и метрики паттерна. |
| `PatternCatalog::checkpoint(): Option<u64>` | Обработанный sequence каталога или None до первичного прохода. |

## Проблемы ошибок

`issue_identity` группирует только error и fatal (v1). Fingerprint `f1_` + SHA-256: environment/service/action и `exception.type` с первыми 5 фреймами `exception.stacktrace` без номеров строк, колонок и адресов (`at …`, Python `File "…"` в обратном порядке). Без `exception.type` используется pattern_id сообщения и action. Поле `fingerprint` добавлено в Tantivy как точное, в агрегатах фильтр вычисляет UDF `log_issue_fingerprint`.

Каталог `patterns.sqlite` версии 4 (`pattern_catalog::SCHEMA`) в том же проходе и с тем же checkpoint ведёт таблицу `issues`: scope, тип, фреймы, шаблон первого события и lifetime first/last. Производные таблицы прежних версий атомарно сбрасываются, файл сжимается VACUUM до проверки дискового бюджета (DROP не уменьшает файл, иначе переполненный каталог не открылся бы при меньшем лимите), затем каталог пересобирается из оставшихся raw событий. Версия каталога повышается вместе с `pattern_identity::INDEX_PAYLOAD` при каждой смене правил нормализации: одной нормализации новых событий недостаточно, накопленные записи продолжили бы занимать лимит. Лимиты `LOGNARA_PATTERN_MAX_ENTRIES`/`_CATALOG_BYTES` общие для паттернов и проблем; ошибка переполнения сообщает оба лимита и фактические значения. Access-log нормализует время и размер ответа, а ServiceMetrics v1 и v2 (`SchemaVersion`, `Counters`, `Gauges`) — время и числовые значения, сохраняя статусы, URL, номер схемы, названия метрик и сервиса. Префиксы строк syslog/postgres (ISO-время в начале, PID `prog[pid]:`, `[pid]`, дочерний PID cron), redis и Linux audit (время, номер записи, `ses=`) и имена veth-интерфейсов Docker тоже становятся переменными. Иначе каждое измерение и каждая строка с временем в префиксе создавали отдельный паттерн, а ошибки с veth — отдельную проблему; именно эти источники переполнили общий лимит каталога. Время не в начале сообщения и прочие числа остаются литералами. Новые JSON-типы переменных `timestamp`/`number` поддерживаются core и Dock совместно; алгоритм и ID незатронутых сообщений остаются v1. `index::ActiveIndex` фиксирует ревизию нормализации в Tantivy commit payload; `IndexCache` перестраивает старый индекс из Parquet при первом запросе. Ограничения обновления, lifetime-истории и сохранённых ID описаны в [контракте паттернов](../../../docs/DockPatternsContract.md).

`POST /v1/issues/search` получает от Dock решённые и вернувшиеся fingerprint и отдаёт счётчики вкладок, сумму событий статуса и проблемы с count/distinct servers/корзинами. `POST /v1/issues/{fingerprint}/details` отдаёт top-5 серверов и до 3 примеров. `POST /v1/issues/recurrences` по одному сегменту после `after` ищет случаи с timestamp не раньше `since`, независимо от готовности каталога. Контракт: [DockIssuesContract](../../../docs/DockIssuesContract.md).

| Метод | Назначение |
|---|---|
| `issue_identity::fingerprint(environment: Option<&str>, service: &str, action: Option<&str>, level: LogLevel, pattern: &Identity, exception: &Exception): Option<Fingerprint>` | Fingerprint проблемы для error/fatal. |
| `issue_identity::valid_id(id: &str): bool` | Проверяет формат `f1_` + 64 lowercase hex. |
| `Exception::parse(attributes: &str): Exception` | Читает exception.type/stacktrace из JSON атрибутов. |
| `issues::id_expr(): Expr` | DataFusion-выражение fingerprint для точного фильтра агрегатов. |
| `issues::search(core: &Core, request: IssueRequest): Result<IssueResponse, QueryError>` | Проблемы статуса и счётчики вкладок по сырым событиям. |
| `issues::details(core: &Core, fingerprint: &str, request: IssueDetailsRequest): Result<IssueDetails, QueryError>` | Серверы, примеры и метрики проблемы. |
| `issues::recurrences(core: &Core, request: RecurrenceRequest): Result<RecurrenceResponse, QueryError>` | Случаи наблюдаемых проблем после checkpoint Dock. |

## Мониторинг инфраструктуры

Relay с персональным токеном отправляет `POST /v1/heartbeat`; `Access::record_heartbeat(relay_id: i64, heartbeat: RelayHeartbeat): Result<usize>` одной транзакцией сохраняет последний отчёт relay и отчёты агентов с hash, зарегистрированным за ним. Relay heartbeat сохраняет package `version` и необязательный `release_version`; старые отправители без нового поля остаются совместимы. `heartbeats` в access.sqlite3 переживает рестарт; более старые отчёты не заменяют новые. Списки admin API добавляют heartbeat и as_of core; до первого отчёта поле может отсутствовать. Относительные возраста ограничены 100*365 днями, перевод в наносекунды выполняется через i128.

`status::status(core: &Core): io::Result<Status>` обслуживает query-защищённый `GET /v1/status`: package version, необязательные `release_version`/`git_commit`, ready, visible sequence/lag, WAL и лимит, число закрытых сегментов, Parquet, индексы включая активный сегмент, oldest event и настроенный retention, total/available filesystem data_dir. Release metadata приходит только из Docker build args; package version не является image tag, локальная сборка без args сериализует `null`. Lag публикации не является p95 доставки; размеры не означают квоту процесса. Размеры закрытого сегмента считаются один раз (`DiskSegment::sizes`), повторно обходится только индекс активного сегмента. Snapshot удерживает сегменты от retention во время подсчёта. Полный [контракт инфраструктуры](../../../docs/DockInfrastructureContract.md).

`POST /v1/logs/sources` принимает `field` service/server/environment, необязательные точные фильтры по всем трём полям и по `relay_id`/`agent_id` (строки; фильтр узла проверяется по колонкам каждого события, поэтому источники вне скоупа не возвращаются), limit 1..1000 и cursor. Он читает имена из Parquet закрытых и Arrow активного сегмента одного snapshot; курсор фиксирует watermark первой страницы и исключает более новые строки, поэтому ingest не нарушает пагинацию. После изменения generation или рестарта следующий cursor получает 410. Обработка занимает общий analytics slot, работает через `spawn_blocking`, уважает query timeout/cancellation и не заводит отдельный каталог. Ответ включает `values`, `next_cursor`, `as_of`.

## Метрики

Точки метрик хранятся в `metrics/YYYY/MM/DD/<id>.parquet`, прошедшие месяцы сливаются в `metrics/YYYY/MM/<id>.parquet` потоком `lognara-compaction` (`series_month_group`, `write_series`), замену публикует материализатор (`Materializer::replace_series`). По умолчанию срока хранения нет; `LOGNARA_SERIES_RETENTION_SECONDS` удаляет файлы, все точки которых старше срока, а поток агрегатов снимает агрегаты суток без файлов. Материализатор извлекает их при добавлении строк в открытый сегмент из `attributes.Metrics` версии 2 (встроенный формат) и из правил. `lognara-hwagent` отправляет встроенные gauge/counter ряды с `service=host` и `server` из `LOGNARA_SERVER` или hostname; реестр host-агента не переписывает source. Правила лежат в `series_definitions`, `RuleSet` пересобирается после каждой записи определения, а один вызов записи строк использует один снимок набора. Поэтому правило действует на новые строки; историю не пересчитывает ([[Design/Metrics]], раздел «Отличия реализации»).

Запрос видит те же данные, что и поиск: Parquet-файлы из `Snapshot.series_files` и открытые точки сегмента. Без определения ряд считается показателем (среднее), если все его точки gauge, иначе приращениями (сумма). Определение задаёт `kind` (`delta`, `cumulative`, `gauge`) и `aggregation`; у `cumulative` всегда сумма приращений.

Необязательные `relay_id`/`agent_id` (query у GET, поля тела у POST) ограничивают `/v1/series`, `/v1/series/sources`, `/v1/series/query`, `/v1/series/lookup` и `/v1/series/alerts/query` точками этого узла, включая baseline `increase`; со фильтром список метрик и источников строится только по таблице `series_nodes` каталога и открытому сегменту, определения без точек узла не выдаются. Подробности хранения узла и инвалидации агрегатов: [[Design/Metrics]]. Необязательные `server` и `environment` сужают запрос сервером и окружением; `GET /v1/series` отдаёт окружения (`environments`) из `series_environments` и открытого сегмента. Для полных суток окна запрос берёт суточный агрегат вместо точек, если он актуален (раздел «Суточные агрегаты»).

Определения уникальны по `(server, service, name)`. `scoped_metrics.rs` хранит индекс источников и серий по серверу; `GET /v1/series?group_by=server` и `GET /v1/series/sources` читают его вместе с открытым снимком. При отсутствии сервера несовместимые эффективные настройки дают `server_required`. Серверный каталог поддерживает фильтры `server`, `service`; `POST /v1/series/lookup` возвращает метаданные выбранных составных ключей. Список источников включает определения без точек; контракт выборки и избранного Dock описан в [MetricsBundle](../../../docs/MetricsBundle.md#выборочные-метаданные-и-избранное).

`metric_import.rs` проверяет переносимые наборы и применяет create/skip/rename/replace атомарно, с проверкой SHA-256 revision каталога. Каталог версии 3 переносит общие определения на известные серверы, удаляет определения без источника и сохраняет историческую идентичность правил. Подробности API, миграции и JSON: [контракт метрик](../../../docs/MetricsBundle.md).

Ошибки разбора и отброшенные точки считаются в `lognara_core_series_*`; построение агрегатов: `lognara_core_series_rollups_built_total` и `lognara_core_series_rollup_errors_total`. Маршруты определений и предпросмотра требуют `LOGNARA_ADMIN_TOKEN`; query-токен даёт только чтение серий. Операционные детали (каталог, слияние, счётчики): `Lognara-core/docs/operations.md`. Структура модулей: [[Core/LognaraCore-ProjectMap]].

### Запросы Dock алертов

`POST /v1/series/alerts/query` защищён query-токеном и возвращает точные raw `count`, `sum`, `avg`, `min`, `max`, reset-aware `increase`, `as_of` Core и свежесть. Запрос фиксирует `(server, service, name, origin)`, optional environment, `need_increase` и до 20 окон 60..604800 секунд. Отсутствующий `need_increase` означает `true` для совместимости; Dock передаёт `true`, только если есть trigger `increase`. Границы каждого окна `[as_of - seconds, as_of)`. Источники и повторные доставки обрабатываются тем же снимком и `dedup`, что и графики; rollups, buckets, split и MAX_SERIES cutoff не применяются. `increase` вычисляется отдельно для полной identity точки; последняя точка до окна служит baseline, уменьшение счётчика трактуется как reset, первая точка без baseline только начинает накопление. При `need_increase=false` baseline Parquet не читается, а `increase` возвращается null; `last_point_at` ищется только за последние пять минут и старшая точка представляется null. Каталог хранит время по области метрики, но не полную identity series: если точная baseline нужна для новой identity при наличии старых данных той же метрики, core всё ещё может читать исторические файлы, пока не найдёт baseline или не исчерпает подходящие файлы.

Endpoint использует отдельный одновременный слот `Core::alert_slots` (один запрос), не занимает два `analytics_slots` интерфейса и исполняется на общем DataFusion runtime с теми же memory pool и query timeout. Dock не проксирует endpoint браузеру. Для раскатки Core обновляется первым; старый Core отвечает Dock статусом incompatible, без события потери Core.

| Метод | Назначение |
|---|---|
| `series::schema(): SchemaRef` | Схема Parquet точек: время UTC, источник, `name`, `origin`, `rule_id`, `labels`, `value`, `event_id`, nullable `relay_id`/`agent_id`. |
| `series::conform(batch: &RecordBatch): Result<RecordBatch>` | Дополняет батч старого файла точек null-колонками текущей схемы при слиянии. |
| `series::encode(points: &[Point]): Result<RecordBatch>` | Строит RecordBatch точек по схеме серий. |
| `SeriesFileMeta::overlaps(&self, from: i64, to: i64): bool` | Есть ли у файла точки во времени `[from, to)`. |
| `extract::native(row: &StoredEvent): (Vec<Point>, bool)` | Точки из `attributes.Metrics` (SchemaVersion 2); флаг - была ошибка разбора. |
| `extract::rules(row: &StoredEvent, rules: &RuleSet): (Vec<Point>, bool)` | Точки всех правил пары сервер/сервис строки. |
| `extract::rule_point(rule: &CompiledRule, row: &StoredEvent): (Option<Point>, bool)` | Точка одного правила: окружение, подстрока, regex, значение, метки. |
| `definitions::validate(input: &DefinitionInput, others: &[Definition], native: bool): Result<(), String>` | Проверяет имя, длины, уникальность, лимит правил и коллизию с native-метрикой. |
| `definitions::validate_rule(rule: &Rule): Result<Regex, String>` | Лимиты правила, компиляция regex, проверка именованных групп. |
| `RuleSet::load(definitions: &[Definition]): Result<RuleSet>` | Проверяет квоту правил каждого источника ([[Design/Metrics]]) и компилирует включённые правила по сервисам и серверам. |
| `RuleSet::for_source(&self, server: &str, service: &str): &[CompiledRule]` | Правила источника без перебора других серверов; пустой срез, если их нет. |
| `LabelGuard::admit(&mut self, rule_id: &str, labels: &str): bool` | Пропускает до 1000 различных наборов меток на правило за время жизни процесса. |
| `definitions::list(core: &Core): Result<Vec<Definition>, QueryError>` | Все определения из каталога. |
| `definitions::create(core: &Core, input: DefinitionInput): Result<Definition, QueryError>` | Проверка, запись и замена набора правил под одной блокировкой каталога. |
| `definitions::update(core: &Core, id: &str, input: DefinitionInput): Result<Option<Definition>, QueryError>` | Замена определения; `None`, если id нет. |
| `definitions::delete(core: &Core, id: &str): Result<bool, QueryError>` | Удаляет определение и пересобирает правила. |
| `series_query::list(core: Arc<Core>): Result<ListResponse, QueryError>` | `GET /v1/series`: серии каталога и открытого сегмента, окружения (`environments`), определения без точек. |
| `series_query::query(core: Arc<Core>, request: QueryRequest): Result<QueryResponse, QueryError>` | `POST /v1/series/query`: корзины, split, `environment`, приращения для cumulative, суточные агрегаты для полных суток; до 20 серий и явные `truncated`/`truncated_count`. |
| `series_query::alert_query(core: Arc<Core>, request: AlertQueryRequest): Result<AlertQueryResponse, QueryError>` | `POST /v1/series/alerts/query`: точные сырые агрегаты окон и freshness без rollup и обрезки серий. |
| `analytics::preview(core: &Core, request: PreviewRequest): Result<PreviewResponse, QueryError>` | Применяет правило к последним строкам сервиса: до 5000 строк, до 50 образцов. |
| `columns::write_parquet_with(path: &Path, schema: SchemaRef, batches: &[RecordBatch], failpoint_name: &str): Result<()>` | Общая запись Parquet для логов и серий. |
| `columns::stream_batches(path: &Path): Result<impl Iterator<Item = Result<RecordBatch>>>` | Потоковое чтение Parquet для слияния дня. |
| `ParquetWriter::create(path: &Path, schema: SchemaRef): Result<ParquetWriter>` | Открывает запись через `.tmp`, ZSTD уровень 3. |
| `ParquetWriter::write(&mut self, batch: &RecordBatch): Result<()>` | Добавляет пачку в файл. |
| `ParquetWriter::finish(self): Result<()>` | Синхронизирует `.tmp` и переименовывает его в итоговый файл. |
| `Catalog::series_files(&self, state: &str): Result<Vec<SeriesFileMeta>>` | Файлы точек по состоянию `ready` или `deleting`. |
| `Catalog::series_names(&self): Result<Vec<SeriesName>>` | Имена серий с первой и последней точкой. |
| `Catalog::series_environments(&self): Result<Vec<SeriesEnvironment>>` | Окружения серий `(service, name, environment)` из `series_environments`. |
| `Catalog::has_native_name(&self, service: &str, name: &str): Result<bool>` | Есть ли у (service, name) native counter или gauge. |
| `Catalog::definitions(&self): Result<Vec<Definition>>` | Определения из `series_definitions`. |
| `Catalog::insert_definition(&self, definition: &Definition): Result<()>` | Добавляет определение. |
| `Catalog::update_definition(&self, definition: &Definition): Result<bool>` | Заменяет определение по id; `false`, если его нет. |
| `Catalog::delete_definition(&self, id: &str): Result<bool>` | Удаляет определение по id. |
| `Catalog::replace_series(&mut self, new: &SeriesFileMeta, old_ids: &[String]): Result<()>` | Одной транзакцией регистрирует слитый файл и переводит исходные в `deleting`. |
| `Catalog::finish_deleting_series(&self, id: &str): Result<()>` | Удаляет строку файла в состоянии `deleting`; вызывается после удаления самого файла. |
| `ActiveSegment::add_points(&mut self, rows: &[StoredEvent], rules: &RuleSet, guard: &mut LabelGuard, metrics: &Metrics): Result<()>` | Извлекает точки пачки, применяет LabelGuard, запоминает окружения серий и обновляет счётчики. |
| `Materializer::seal_series(&self, segment: &ActiveSegment): Result<Option<SeriesFile>>` | Пишет Parquet точек сегмента; без точек файла нет. |
| `Materializer::compact(&mut self): Result<()>` | Сливает один день, в котором все файлы старше порога тишины и их не меньше двух. |

## Суточные агрегаты

Фоновый поток `lognara-rollups` (`Lognara-core/src/rollup.rs`) строит по одним суткам UTC агрегаты из файлов `metrics/` в `rollups/1h/` и `rollups/12h/`; регистрация в таблице `series_rollups` каталога. `Core::open` запускает поток, `Core::shutdown` останавливает его раньше материализатора. Ошибки построения не меняют готовность core. Уровни по возрасту, отпечаток, ночная перепроверка, план чтения и числа: [[Design/Metrics]], раздел «Суточные агрегаты». Тесты: `tests/rollups.rs`, `tests/series_query.rs`, `tests/crashes.rs` (`crashes_in_rollup_builds_leave_one_registered_rollup_after_restart`).

| Метод | Назначение |
|---|---|
| `rollup::schema(): SchemaRef` | Схема агрегата: `bucket`, ключи точки, `sum`, `count`, `min`, `max`, `last`, `last_ts`. |
| `rollup::spawn(core: Arc<Core>): std::io::Result<JoinHandle<()>>` | Запускает поток `lognara-rollups`; ошибка рантайма только логируется. |
| `rollup::usable_rollup(rollups: &[Arc<RollupFile>], snapshot: &Snapshot, day_start: i128, step_seconds: u64): Option<Arc<RollupFile>>` | Агрегат суток, если шаг кратен корзине, в открытом сегменте нет точек суток и отпечаток совпадает. |
| `rollup::resolution(day_end: i128, now: i128, config: &Config): Option<u32>` | Корзина по концу суток: `None` для суток моложе `LOGNARA_SERIES_RAW_DAYS`, 3600 до `LOGNARA_SERIES_HOURLY_DAYS`, иначе 43200. |
| `rollup::day_start(day: Date): i128` | Начало суток UTC в наносекундах без зажатия к i64. |
| `rollup::window(day: Date): (i64, i64)` | Окно суток для чтения файлов серий, границы зажаты в диапазон i64. |
| `rollup::key(day: Date): String` | Ключ суток `YYYY-MM-DD`. |
| `rollup::directory(resolution: u32): &'static str` | Каталог разрешения: `1h` или `12h`. |
| `rollup::candidate_days` | Только сутки UTC с точками. Для многодневных файлов читает колонку timestamp и кеширует даты по ID до замены файла. Нечитаемый файл пропускается до рестарта с предупреждением, очистка лишних агрегатов на это время отключается. Сначала строятся самые свежие подходящие сутки, будущие ждут своего срока. Очистка лишних агрегатов выполняется после сборки. |
| `rollup::fingerprint(files: &[Arc<SeriesFile>], window: (i64, i64)): String` | SHA-256 отсортированного списка `id:rows` файлов, пересекающих окно. |
| `rollup::open_points(snapshot: &Snapshot, day_start: i128): bool` | Есть ли в открытом сегменте точки суток. |
| `rollup::build(core: &Core, snapshot: &Snapshot, day: Date, resolution: u32): Result<Vec<RecordBatch>>` | Агрегирует файлы точек суток с дедупликацией; открытый сегмент не входит. |
| `rollup::remove_if_exists(path: &Path): Result<()>` | Удаляет файл, если он есть, и синхронизирует каталог. |
| `Worker::run(self)` | Цикл: шаг, затем пауза: после построенных суток `LOGNARA_SERIES_ROLLUP_PAUSE_MS`, без работы 60 секунд, 60 секунд после ошибки. |
| `Worker::step(&mut self): Result<Step>` | Восстановление при первом шаге, очистка заменённых файлов, ночная проверка, затем не больше одних суток. |
| `Worker::apply(&mut self, snapshot: &Snapshot, day: Date, target: Option<u32>, digest: String): Result<()>` | Строит агрегат суток (при `None` только снимает старый) и публикует замену. |
| `Worker::write(&self, day: Date, resolution: u32, digest: String, batches: &[RecordBatch]): Result<RollupFile>` | Пишет Parquet через `.tmp` в файл с UUID v7. |
| `Worker::publish(&mut self): ()` | Публикует `Core::rollups` для читателей, порядок по дню и разрешению. |
| `Worker::schedule_nightly(&mut self): ()` | Раз в сутки UTC в час `LOGNARA_SERIES_ROLLUP_HOUR_UTC` ставит все сутки с агрегатом на принудительную пересборку. |
| `Worker::recover(&mut self): Result<()>` | Удаляет файлы `deleting`, снимает строки без файла, удаляет незарегистрированные `.parquet` и `.tmp`. |
| `Worker::finish_deletions(&mut self): Result<()>` | Удаляет заменённые агрегаты, которых не держит ни один читатель. |
| `Catalog::rollups(&self, state: &str): Result<Vec<RollupMeta>>` | Агрегаты в состоянии `ready` или `deleting`. |
| `Catalog::replace_rollups(&mut self, new: Option<&RollupMeta>, retired: &[String]): Result<()>` | Одной транзакцией переводит старые строки в `deleting` и регистрирует новую как `ready`. |
| `Catalog::finish_deleting_rollup(&self, id: &str): Result<()>` | Удаляет строку агрегата в состоянии `deleting` после удаления файла. |
| `series_query::read_buckets(core: &Core, snapshot: &Snapshot, request: &QueryRequest, step: i64, from: i64, to: i64): Result<Vec<RecordBatch>>` | Объединяет строки точек и агрегатов и сворачивает их по корзине, split и серии. |
| `series_query::plan(core: &Core, snapshot: &Snapshot, step_seconds: u64, from: i64, to: i64): (Vec<Arc<RollupFile>>, Vec<(i64, i64)>)` | Делит окно по суткам: агрегаты для полных суток, остальное диапазонами точек. |
| `series_query::raw_rows(core: &Core, snapshot: &Snapshot, request: &QueryRequest, step: i64, ranges: &[(i64, i64)]): Result<Option<DataFrame>>` | Строки точек в диапазонах; `None`, если диапазонов нет. |
| `series_query::rollup_rows(core: &Core, files: &[Arc<RollupFile>], request: &QueryRequest, step: i64): Result<Option<DataFrame>>` | Строки агрегатов той же формы, что точки; `None`, если агрегатов нет. |
| `series_query::merge(rows: DataFrame): Result<DataFrame>` | На корзину, split и серию: суммы складываются, минимум и максимум по значению, последнее значение по времени. |

## Эксплуатация и проверки

`Lognara-core/docs/operations.md` описывает все переменные, запуск за TLS-прокси, остановку, резервную копию всего каталога и восстановление. SIGTERM/SIGINT прекращает HTTP, дорабатывает WAL и закрывает открытый сегмент. Метрики Prometheus защищены query-токеном; health доступен без токена. В примере Compose корневого README каталог `LOGNARA_DATA_DIR` монтируется из `LOGNARA_CORE_DATA` (папка на хосте) или volume `lognara-core-data`.

`tests/crashes.rs` запускает настоящий бинарник с feature `crash-tests`: завершение до rename WAL, после fsync, записи Parquet, до/после SQLite-транзакции, после очистки WAL; отдельно SIGKILL после 204. В production feature выключен. `tests/e2e.rs` запускает настоящие agent, relay и core, проверяет API чтения и доступ; временно останавливает HTTP core, принимает логи через agent с `202`, после восстановления проверяет наличие всех сообщений.

Аварийные проверки также включают остановку до fsync, во время записи Parquet и после пометки retention `deleting`. Двухосевое ревью и исправления описаны в `docs/review.md`: бюджет модели/поиска, классификация транспортных ошибок и ожидание конкурентных повторов.

Стенд `examples/load.rs` генерирует поток и измеряет HTTP ACK, поиск, гистограмму и выборочную видимость от ACK. `scripts/benchmark.py` запускает release-процессы, снимает RSS/CPU/диск/WAL, сохраняет JSON и логи, выполняет graceful shutdown. Настройки и ограничения измерений — `docs/benchmark.md`. Цель 10000/с на 4 CPU / 8 GiB требует проверки именно на этом оборудовании.

Контрольная проверка: 18 001 000 событий за 1800 секунд без ошибок, p99 ACK 21,02 мс, p99 видимости 1,276 с, пик измеренного RSS 426,5 MiB. После рестарта все события доступны аналитике и поиску; 73 сегмента, 8,40 GiB, WAL пуст. Фактический стенд macOS 10 CPU / 16 GiB; целевая приёмка на 4 CPU / 8 GiB не выполнена. Подробности и числовой JSON: `docs/benchmark-results.md`, `docs/benchmark-results.json`. Тесты: 25 core и 40 relay, fmt/clippy прошли.

| Метод | Назначение |
|---|---|
| `Metrics::render(): String` | Сериализует низкокардинальные счётчики/gauges Prometheus, в том числе `lognara_core_series_*`. |
| `main::shutdown()` | Ждёт SIGINT или SIGTERM. |

## Реестр подключений

`access.sqlite3` в `data_dir` хранит relay и агентов отдельно от `catalog.sqlite`. SQLite использует WAL, FULL, foreign keys и отдельный `user_version=3`; версия 1 мигрирует созданием `retired_agent_tokens(token_hash, agent_id ON DELETE CASCADE)`, версия 2 - колонкой `relays.kind` (`relay` или `host`, по умолчанию `relay`). Старый core не открывает версию 3, откат после раскатки невозможен. Карты relay-токенов и хешей агентов (текущих и retired) перезагружаются при создании, ротации и удалении; переименование карту не меняет. Реестр открывается после захвата `core.lock`. Идентификаторы i64 не переиспользуются, `created_at` — RFC3339 UTC.

Токен: 32 системных случайных байта в hex с префиксом `lnr_` для relay или `lna_` для агента. Plaintext выдаётся только при создании или перевыпуске; БД хранит SHA-256. Имя после trim: 1..64 символа, без управляющих. Relay-имена уникальны глобально, имена агентов внутри relay. Relay с агентами удалить нельзя.

POST `/v1/admin/agents/{id}/rotate-token` с admin Bearer, без тела, возвращает 200 `{agent, token}` с `Cache-Control: no-store`, неизвестный ID — 404 `not_found`. `Access::rotate_agent_token` одной транзакцией заменяет только token_hash; ID, имя, relay, created_at и heartbeat сохраняются. После commit новый хеш виден в `/v1/agents`, старый отсутствует; relay применяет замену при следующей успешной синхронизации (обычный интервал 10 секунд, при недоступном core работает по кешу). Повтор запроса выпускает ещё один новый токен; автоматические повторы клиента не используются.

PATCH `/v1/admin/relays/{id}` и `/v1/admin/agents/{id}` принимают только `{name}`. Имена проходят ту же trim/длину/управляющие символы и проверку уникальности, что при создании; конфликт — 409 `name_taken`, host-узлы — 409 `host_node`. Переименование меняет только display name: ID, токены, created_at, heartbeat, события и сохранённые фильтры не меняются. PATCH `/v1/admin/hosts/{id}` атомарно обновляет имена relay и встроенного агента в одной SQLite-транзакции.

`LOGNARA_ADMIN_TOKEN` обязателен и отличается от `LOGNARA_QUERY_TOKEN`; `LOGNARA_INGEST_TOKEN` удалён. Admin API: GET/POST `/v1/admin/relays`, `/v1/admin/agents`, PATCH и DELETE по `/{id}`. SQLite вызывается через `spawn_blocking`. Ошибки JSON `{"error":"code"}`: invalid_name/invalid_request (400), relay_not_found/not_found (404), name_taken/relay_has_agents/host_node (409).

POST `/v1/batches` и GET `/v1/agents` проверяют SHA-256 персонального relay-токена по RwLock-карте до чтения тела. Один Bearer-заголовок, схема без учёта регистра. Relay получает только хеши своих агентов в `{"agents":["sha256 hex"]}`. После удаления relay карта обновляется и токен даёт 401. Поля источника не сверяются; принадлежность событий задаёт хеш агента группы (раздел «Идентичность узла»).

| Метод | Назначение |
|---|---|
| `Access::open(path: &Path): Result<Access>` | Открывает реестр и карту relay-токенов. |
| `Access::create_relay(name: &str): Result<CreatedRelay>` | Создаёт relay и один раз выдаёт токен. |
| `Access::create_agent(name: &str, relay_id: i64): Result<CreatedAgent>` | Создаёт агента для существующего relay. |
| `Access::list_relays(): Result<Vec<Relay>>` | Возвращает профили без токенов. |
| `Access::list_agents(): Result<Vec<Agent>>` | Возвращает агентов без токенов. |
| `Access::delete_relay(id: i64): Result<()>` | Удаляет relay без агентов и отзывает доступ. |
| `Access::delete_agent(id: i64): Result<()>` | Удаляет агента из списка relay. |
| `Access::relay_for_token(hash: &[u8;32]): Option<i64>` | Проверяет хеш без SQLite. |
| `Access::agent_hashes(relay_id: i64): Result<Vec<String>>` | Возвращает хеши агентов relay. |
| `api::authorize_relay(access, request, next): Response` | Проверяет токен и добавляет id relay в extensions. |

`tests/access.rs`: CRUD, права, изоляция, отзыв и восстановление реестра. Нагрузочный скрипт задаёт admin-токен, регистрирует relay и передаёт его токен load через `LOGNARA_CORE_TOKEN`.

Каталог паттернов и агрегаты метрик работают отдельными фоновыми потоками. `pattern_catalog::next_chunk` сохраняет ограниченный снимок raw-логов без `series_files`: серии метрик не участвуют в идентичности паттернов и проблем.

### Хосты

Хост-агент ([[Host/LognaraHwAgent]]) отправляет пачки прямо в core без relay. В реестре хост - строка `relays` с `kind='host'` и единственный встроенный агент с тем же хешем токена (префикс `lnh_`); `Access::create_host` создаёт обе строки одной транзакцией. Хост аутентифицируется на `/v1/batches` и `/v1/heartbeat` как relay, а группы пачки подписывает хешем своего токена, поэтому существующая проверка принадлежности агента relay и материализация `relay_id`/`agent_id` работают без изменений приёма. Скоупы MCP-токенов и алертов ограничивают хост как обычный узел.

Admin API: POST `/v1/admin/hosts` `{name}` → 201 `{relay, agent, token}`; POST `/v1/admin/hosts/{id}/rotate-token` → 200 с новым токеном; DELETE `/v1/admin/hosts/{id}` удаляет агента, relay и heartbeat; ответы с токеном несут `Cache-Control: no-store`. Ротация одной транзакцией меняет хеш relay и агента и переносит старый хеш в `retired_agent_tokens`: старый токен сразу перестаёт авторизовать, а пачки из `pending/` хоста, подписанные старым хешем, принимаются новым токеном и относятся к тому же узлу. Обычные операции над узлом хоста (`/v1/admin/agents` с его relay, удаление relay или агента, ротация токена агента) отклоняются с 409 `host_node`. `GET /v1/admin/relays` добавляет поле `kind`.
Admin API: POST `/v1/admin/hosts` `{name}` → 201 `{relay, agent, token}`; PATCH `/v1/admin/hosts/{id}` переименовывает обе строки одной транзакцией; POST `/v1/admin/hosts/{id}/rotate-token` → 200 с новым токеном; DELETE `/v1/admin/hosts/{id}` удаляет агента, relay и heartbeat; ответы с токеном несут `Cache-Control: no-store`. Ротация одной транзакцией меняет хеш relay и агента и переносит старый хеш в `retired_agent_tokens`: старый токен сразу перестаёт авторизовать, а пачки из `pending/` хоста, подписанные старым хешем, принимаются новым токеном и относятся к тому же узлу. Переименование сохраняет оба ID, токен, heartbeat и данные. Обычные операции над узлом хоста (`/v1/admin/agents` с его relay, удаление relay или агента, ротация токена агента) отклоняются с 409 `host_node`. `GET /v1/admin/relays` добавляет поле `kind`.

## Алерты на логи

Query-auth `POST /v1/logs/alerts/query` (`Lognara-core/src/log_alerts.rs`) принимает `{rules: [{id, filters, text?, after_sequence?}]}`, 1..100 правил. Фильтры и текст проверяются как у поиска. Для каждого правила считаются события с `sequence` больше `after_sequence` и не больше watermark снимка: новизна определяется порядком материализации, а не временем события, поэтому поздняя доставка или старое время события не теряют совпадение и не учитывают его дважды. Без `after_sequence` правило получает только базовую линию (count 0). Ответ: `as_of`, общий `watermark` (следующий `after_sequence`) и для каждого правила `count` и до трёх последних совпадений. Если примеры не помещаются в `LOGNARA_SEARCH_MEMORY_BYTES`, они читаются по одному с третью бюджета: слишком большие attributes заменяются той же отметкой, что и в поиске, а событие, не помещающееся и без них, пропускается. `count`, `watermark` и остальные правила от этого не зависят; ошибки хранилища по-прежнему возвращают 503. Сегменты с `last_sequence <= after_sequence` не открываются. Запрос занимает общий `alert_slots` (1) и deadline запросов; занятость возвращает 503. Формат хранения не меняется. Тесты: `Lognara-core/tests/log_alerts.rs`.
