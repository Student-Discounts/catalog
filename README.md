# Catalog Service

Опубликованные места и скидки Student Discounts. Java 25, Spring Boot 4.1.2, PostgreSQL 17 + PostGIS 3.5, Spring JDBC, Flyway, Kafka.

## Что реализовано

- Модель места, скидки, категории, расписания и подтверждений; ограничения данных и миграции.
- Публикация проверенного снимка, защита от повторов и конфликтующих изменений места/скидки.
- Приём событий Submission в durable inbox. Публикация после подтверждённого APPROVED, снимка и метаданных одной версии.
- `OfferPublished` и `OfferPublicationConflicted` по действующему контракту Submission.
- `CatalogChanged`: независимые версии снимков, группировка расписания, изменения категории, статуса и данных.
- Outbox с подтверждением Kafka, порядком внутри ключа, повтором без смены ID и задержкой после сбоя.
- JSON Schema сериализация событий поиска через Confluent-совместимый Registry.
- Автоматическое истечение скидок после окончания местного дня.
- Отдельный публичный API полной карточки и прежний внутренний API для Submission.
- Приостановка, восстановление и архив предложений модератором с журналом действий. `SubmissionSuspended` и `SubmissionArchived` для Submission, `CatalogChanged` для Search, возврат в выдачу после повторного одобрения, публикация исправленной версии заявки поверх прежней.
- Проверка access-токена auth по контракту docs#22 на маршрутах модерации.
- Изменение (CHANGE) истёкшей скидки возвращает её в выдачу (FR-026).
- Поиск возможных дубликатов места до создания новой карточки (FR-017): кандидаты по адресу, расстоянию, названию и условиям скидок, без автоматического объединения.
- Сквозной `X-Correlation-ID` в ответах, логах и событиях, пробы liveness/readiness и метрики Prometheus по очередям outbox, публикациям и статусам предложений.

[Подробный план и результаты анализа](docs/IMPLEMENTATION-PLAN.md) · [Контракты, настройки и интеграция](docs/INTEGRATION.md) · [Публичный OpenAPI](src/main/resources/static/openapi.json)

## Границы интеграции

Реализация опирается на `submission dev c8c1eed` и принятые документы `docs dev 4f4dd1f`.

Submission публикует `SubmissionPublicationMetadata` с dev 9b20c4b (submission#3): сохранённый часовой пояс версии, тип заявки и исходную версию места. Каталог публикует карточку только после APPROVED, снимка и metadata одной версии.

Search: consumer `CatalogChanged` есть в ветках `feature/search-core` и `integration/first`, в dev Search пока каркас приложения.

Confluent-совместимый Registry и subject `catalog.search.events-value` выбраны здесь как конкретный вариант для последующей интеграции. Поля `CatalogChanged` соответствуют принятому контракту. Общий Registry и consumer Search ещё нужно подключить.

Модель заявок, их черновики и проверку обязательных полей повторно не реализуем: они принадлежат Submission. Модерация, проверка файлов и членство организаций остаются у своих владельцев. Внутренний GET /catalog/v1/places/{id} возвращает organizationId из places.organization_id. При отсутствии привязки представительство запрещено.

## Сборка и тесты

Нужны JDK 25 и Docker. Используются настоящие PostgreSQL/PostGIS и Kafka через Testcontainers; нет H2 и пропуска контейнерных тестов.

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
./gradlew build
```

На другом компьютере укажите путь к своему JDK 25. Для отдельного профиля Colima:

```bash
colima start --profile sd-model --activate=false
export DOCKER_HOST="unix://$HOME/.colima/sd-model/docker.sock"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
./gradlew build
```

На ARM для `postgis/postgis:17-3.5` нужна эмуляция amd64. Gradle Wrapper фиксирует версию 9.1.0. Новый сериализатор загружается из официального Maven-репозитория Confluent, ограниченного группой `io.confluent`.

Отчёт: `build/reports/tests/test/index.html`. Тесты проверяют публикацию, реальные SQL-ограничения, обновление существующей БД, HTTP, события, версии, повторы, конфликты, местную полночь, конкурентных отправителей и Kafka. Registry проверяется официальным сериализатором с тестовым клиентом, не внешним сервером.

## Локальный запуск

```bash
docker compose up -d --wait
./gradlew bootRun --args='--spring.profiles.active=local'
```

Приложение слушает `127.0.0.1:8084`, PostgreSQL — `127.0.0.1:5436`. Порт 8084 совпадает с upstream каталога в Kong (`gateway/kong.yml`), 5436 выбран, чтобы не пересекаться с базами auth (5432), submission (5433), moderation (5434), media и search (5435).

Ошибки сервиса, включая неизвестный путь, возвращаются в формате `application/problem+json`: `type`, `status`, `code` и `correlationId` (см. «Наблюдаемость»).

Kong обращается к сервисам через `host.docker.internal`. На macOS с Colima или Docker Desktop это доходит до `127.0.0.1`. На Linux `host-gateway` указывает на адрес моста, поэтому нужен `CATALOG_BIND_ADDRESS=0.0.0.0`. По умолчанию каталог остаётся на loopback: внутренние маршруты `/catalog/v1` отдают приватные поля без сервисной аутентификации, их нельзя открывать в сеть. Локальные credentials есть только в Compose и локальном профиле. Вне локального профиля нужны `CATALOG_DB_URL`, `CATALOG_DB_USER`, `CATALOG_DB_PASSWORD`.

При таком запуске доступны чтение и обработка сроков. Kafka consumer/отправители выключены, outbox сохраняется. Для включения нужны брокер, топики, metadata-издатель и Registry; флаги и порядок приведены в [инструкции интеграции](docs/INTEGRATION.md).

База изначально пустая. Прикладные изменения справочника выполняются через `CatalogCategories.save`, который обновляет поисковые снимки связанных мест. Прямые SQL-изменения справочника обходят генерацию событий. Публичного административного API категорий нет.

## HTTP

| Маршрут | Доступ и содержание |
|---|---|
| `GET /api/v1/catalog/places/{id}` | Публичная карточка с доступными предложениями, без закрытых заметок и подтверждений |
| `GET /api/v1/catalog/places/duplicates?lat&lon&name&addressLine&conditions&limit` | Возможные дубликаты среди опубликованных мест для формы новой карточки |
| `GET /openapi.json` | Спецификация публичного API |
| `GET /catalog/v1/categories/{code}` | Внутренний: `code`, `name`, `sortOrder`, `isActive` |
| `GET /catalog/v1/places/{id}` | Внутренний: место, `location.lat/lon`, `timezone`, `rowVersion` |
| `GET /catalog/v1/offers/{id}` | Внутренний: `id`, `placeId`, `status`, `rowVersion`, `placeRowVersion`, полный `payload` с местом той же ревизии |
| `GET /api/v1/catalog/moderation/offers/{id}` | Модератор: состояние предложения, публикация, история действий |
| `GET /api/v1/catalog/moderation/places/{id}` | Модератор: место и все предложения, включая скрытые |
| `POST /api/v1/catalog/moderation/offers/{id}/suspend` · `/restore` · `/archive` | Модератор: скрыть, вернуть, отправить в архив |
| `GET /api/v1/catalog/moderation/places/duplicates` | Модератор: те же кандидаты среди всех мест, включая скрытые, со статусами предложений |
| `POST /api/v1/catalog/moderation/places/{id}/archive` | Модератор: место закрылось, архив всех предложений |
| `GET /actuator/health` | Проверка состояния без закрытых подробностей |
| `GET /actuator/health/liveness` · `/readiness` | Пробы Kubernetes; readiness включает БД |
| `GET /actuator/prometheus` | Метрики для Prometheus, только внутренняя сеть |

Внутренние маршруты содержат `source.note` и ссылки на подтверждения: не публиковать их через Gateway. Submission вызывает их без bearer-токена; этот существующий контракт сохранён. Межсервисную защиту задаёт окружение, нельзя выдавать loopback-привязку за настроенную production-аутентификацию.

Публичная карточка включает только ACTIVE внутри общего срока. Место без таких предложений возвращает 404. Расписание отображается, но не применяется как фильтр «действует сейчас».

Публичные ответы не запрещают кэширование (`Cache-Control` каталог не выставляет), ответы модерации идут с `no-store`. URL с `;` или закодированным `/` отклоняется до контроллера: 400 problem+json `MALFORMED_REQUEST`.

Маршруты модерации требуют bearer-токен auth с разрешением `REPORT_REVIEW`; правила переходов, события и коды ошибок — в [разделе 5 интеграции](docs/INTEGRATION.md#5-приостановка-и-архив). Остальные маршруты токен не читают.

## Наблюдаемость

Каждый ответ несёт `X-Correlation-ID`. Значение от Kong принимается, если это 1–64 символа `A-Z a-z 0-9 . _ -`; иначе каталог выдаёт новый UUID. Тот же id попадает в тело ошибки, в каждую строку лога (`[correlationId=…]`) и в события `SubmissionSuspended`/`SubmissionArchived`, вызванные действием модератора. Фоновая публикация и приём событий Submission пишут в лог correlationId заявки.

`/actuator/health/liveness` отвечает, пока процесс жив; `/actuator/health/readiness` дополнительно проверяет PostgreSQL. Подробности состояния наружу не отдаются.

`/actuator/prometheus` публикует стандартные метрики JVM, пула соединений и HTTP (`http_server_requests_seconds` — гистограмма по шаблону маршрута, квантили считаются в PromQL через `histogram_quantile`). Метрики каталога снимаются запросом к БД раз в `CATALOG_METRICS_SAMPLE_DELAY_MS` (15 с):

| Метрика | Что показывает | Когда тревожиться |
|---|---|---|
| `catalog_outbox_pending{topic}` | События, ещё не подтверждённые Kafka | Растёт долго — отправитель выключен или брокер недоступен |
| `catalog_outbox_failing{topic}` | Из них уже падавшие при отправке | Больше нуля дольше нескольких минут |
| `catalog_outbox_oldest_age_seconds{topic}` | Возраст самого старого неотправленного события | Поиск или Submission видят устаревшие данные |
| `catalog_offers{status}` | Предложения по статусам | Резкий рост SUSPENDED или ARCHIVED |
| `catalog_publications_waiting` | Одобренные заявки, ещё не опубликованные | Не уходит в ноль — обработчик стоит |
| `catalog_publications_blocked` | Одобренные заявки, которые каталог отказался публиковать | Любое значение больше нуля: нужен разбор `publication_error` |
| `catalog_inbox_quarantined` | Некорректные сообщения Submission в карантине | Любой рост |
| `catalog_metrics_failed_samples` | Неудачные съёмы метрик | Растёт — БД недоступна для каталога |

`topic` — `catalog.search.events` или `submission.workflow.v1`. Маршрут `/actuator` в Kong не публикуется; Prometheus забирает метрики напрямую с пода.

## Данные и восстановление

V1/V2 сохранены без изменений. V3 добавляет версии поисковых снимков и порядок outbox; V4 — inbox, версии и метаданные; V5 — задержку повторной доставки; V6 — приватный карантин некорректных сообщений; V7 — журнал действий модераторов, уведомления Submission о скрытии и архиве и версия места на момент публикации. Flyway применяется при запуске.

Начальная выгрузка создаёт поисковые события для мест без ранее сохранённого снимка. Она не заменяет восстановление целиком потерянного индекса: для этого команде нужно согласовать snapshot/replay и retention.

Сохраняйте PostgreSQL вместе с inbox/outbox и снимками. После сбоя подтверждённые сообщения могут прийти повторно. Не очищайте outbox, inbox и историю Flyway для обхода ошибки. Ошибка публикации не превращается в успех: `publication_outcome=BLOCKED` и код причины доступны в `catalog_submission_state`.

Проверено 4 декабря 2026: `./gradlew javaFormat build` — **85 тестов, 0 ошибок, 0 пропусков**. Полный Spring/Kafka-сценарий проверен с действующими слушателями и фоновыми обработчиками; миграции проверены как на пустой БД, так и поверх V2 с данными. Подробности и границы проверки — в [плане реализации](docs/IMPLEMENTATION-PLAN.md#6-результат-выполнения).
