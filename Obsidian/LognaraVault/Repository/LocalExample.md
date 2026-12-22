# Пример развёртывания core и dock

Parent: [[../Index]]

## Назначение и состав

`Example/` содержит пример запуска [[Core/LognaraCore]] и [[Dock/LognaraDock]] из готовых образов на одной машине за nginx. Сборки из исходников, тестового приложения, agent и relay в нём нет: relay и агенты подключаются отдельно после регистрации в dock.

| Файл | Назначение |
|------|------------|
| `Example/docker-compose.yml` | Проект `lognara`: сервисы `lognara-core` и `lognara-dock`, образы `docker.barkfluff.com/lognara-core` и `lognara-dock` с тегом `LOGNARA_IMAGE_TAG` (по умолчанию `master`). |
| `Example/.env.example` | Заготовка `.env`: тег образов, admin/query-токены, срок хранения и `RUST_LOG`. |
| `Example/lognara.conf` | Пример nginx: TLS для домена dock (SSE `/api/logs/stream` без буферизации) и домена приёма, где открыты только `/v1/batches`, `/v1/agents` и `/v1/heartbeat`. |

## Настройка

- `LOGNARA_ADMIN_TOKEN` и `LOGNARA_QUERY_TOKEN` обязательны: без них Compose не запускается. Dock получает их как `LOGNARA_DOCK_CORE_ADMIN_TOKEN` и `LOGNARA_DOCK_CORE_TOKEN`. MCP включает `LOGNARA_DOCK_MCP_ENABLED` (по умолчанию `false`), срок хранения задаёт `LOGNARA_RETENTION_SECONDS` (по умолчанию 604800).
- Публичный адрес dock (`LOGNARA_DOCK_PUBLIC_URL`) записан в Compose, домены и сертификаты - в `lognara.conf`; для своего домена их меняют вручную.
- Внешняя Docker-сеть `lognara-network` создаётся заранее. Порты публикуются только на `127.0.0.1:7402` и `127.0.0.1:7403`; dock обращается к core по `http://lognara-core:7402`.
- Оба контейнера работают от `1000:1000`. Данные лежат рядом с Compose: `core-data`, `dock-data` и `auth`; папки должны быть доступны этому пользователю на запись. Файл `auth/htpasswd` создаётся до первого входа, каталог монтируется целиком для атомарной смены пароля ([руководство dock](../../../Lognara-dock/README.md)).
- Healthcheck в Compose нет; `depends_on` задаёт только порядок запуска. Остановка ждёт до 30 секунд.

Проверка конфигурации с заполненным `.env`: `docker compose -f Example/docker-compose.yml config --quiet`.
