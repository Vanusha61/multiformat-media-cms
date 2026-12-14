# CMS мультиформатного медиа-портала

**Автор: Людвиков Иван Олегович, МФТИ / Нетология, BHEMBD-25.**

Один итоговый проект для «Язык Java» и «Нереляционные базы данных»: Java 17, Spring Boot 3.5.5, Spring Web, Spring Data JPA, Spring Security, PostgreSQL 17, Redis 7.4. Выбран Redis, MongoDB не требуется.

## Запуск

Нужен Docker Desktop с Linux engine и Compose v2.

```shell
git clone https://github.com/Vanusha61/multiformat-media-cms.git
cd multiformat-media-cms
docker compose up --build -d
docker compose logs -f app
```

- API: http://localhost:18080/api/contents
- Swagger UI: http://localhost:18080/swagger-ui.html
- OpenAPI JSON: http://localhost:18080/v3/api-docs
- Готовность: http://localhost:18080/actuator/health

В Swagger сначала зарегистрируйтесь через POST /api/auth/register, затем Authorize → логин/пароль HTTP Basic. Пароли в PostgreSQL хранятся как BCrypt-хеши. Демо предназначено для localhost; при размещении в интернете нужны HTTPS и rate limiting.

Порты привязаны к 127.0.0.1: HTTP 18080, PostgreSQL 15432, Redis 6379. Переопределения Compose: CMS_HTTP_PORT, CMS_DB_PORT, CMS_DB_PASSWORD. Пароль cms_local_dev — открытое значение только для локального демо, не настоящий секрет. .env исключён из Git. Именованные volumes сохраняют данные после остановки.

Остановка: `docker compose stop`. Повторный запуск: `docker compose up -d`.

## Демонстрация

В PowerShell из корня:

```powershell
./scripts/demo.ps1
```

Скрипт регистрирует случайного пользователя, создаёт статью, видео и подкаст с эпизодом, читает статью дважды (кэш), отправляет 3 запроса просмотра статьи от одного посетителя (засчитывается 1) и 1 видео, показывает рейтинг/счётчик, обновляет статью и проверяет сброс кэша, удаляет подкаст. Статья и видео остаются для осмотра. URL медиа демонстрационные: сервер хранит ссылки, но не скачивает файлы.

## REST API

| Метод и путь | Назначение | Доступ |
|---|---|---|
| POST /api/auth/register | Регистрация username/password | Публичный |
| GET /api/contents?type=ARTICLE&page=0&size=20 | Список, фильтр, пагинация, новые сначала | Публичный |
| GET /api/contents/{id} | Материал из кэша / PostgreSQL | Публичный |
| POST /api/contents | Создать | Авторизованный |
| PUT /api/contents/{id} | Полная замена | Только автор |
| DELETE /api/contents/{id} | Удалить и очистить аналитику | Только автор |
| POST /api/contents/{id}/view | Учесть просмотр | Публичный |
| GET /api/analytics/top?limit=10 | Популярность за 60 минут | Публичный |
| GET /api/analytics/{id} | Общее число просмотров | Публичный |

Публичный GET детали сам не увеличивает просмотры: клиент отдельно вызывает POST /view. Одинаковый посетитель/материал повторно не засчитывается 60 секунд. Fingerprint — SHA-256 от remoteAddr и ограниченного User-Agent; исходные IP/UA в Redis не сохраняются, X-Forwarded-For не доверяется. Это ограниченная защита от повторов, а не идентификация человека: NAT может объединить посетителей, UA можно сменить. Глобально допускается 100 новых просмотров/секунду и 10000 событий окна; превышение — 429. page >= 0, size и limit от 1 до 100. Рейтинг общий для статей, видео и подкастов.

Поля запросов (полная схема есть в Swagger):

- Общие: type (ARTICLE/VIDEO/PODCAST), title, необязательный publishedAt ISO-8601 (по умолчанию сейчас). author определяется учётной записью, не подменяется запросом.
- ARTICLE: text, без полей медиа.
- VIDEO: url HTTPS, положительный durationSeconds, без текста и эпизодов.
- PODCAST: url HTTPS аудиофайла и непустой episodes: title, url HTTPS, положительный durationSeconds каждого эпизода.

Пример статьи:

```json
{"type":"ARTICLE","title":"Java и Redis","text":"Мой первый материал"}
```

Пример видео:

```json
{"type":"VIDEO","title":"Демонстрация","url":"https://example.org/demo.mp4","durationSeconds":120}
```

Пример подкаста:

```json
{"type":"PODCAST","title":"IT-подкаст","url":"https://example.org/feed.mp3","episodes":[{"title":"Эпизод 1","url":"https://example.org/1.mp3","durationSeconds":60}]}
```

Ошибки: 400 — некорректные данные/параметры, 401 — нет действительной аутентификации, 403 — чужой материал, 404 — не найден, 409 — конфликт логина/конкурентного изменения. PUT — полная замена, не PATCH. Существование учётной записи не даёт прав менять чужой контент.

## Redis: соответствие критериям NoSQL

| Критерий | Реализация |
|---|---|
| Sorted Sets, 3 балла | ZSET ranking: score — просмотры за скользящие 60 минут, ZINCRBY, чтение по убыванию |
| Кэш Spring, 3 балла | @Cacheable детали, JSON DTO, @CacheEvict на PUT/DELETE; transaction-aware CacheManager |
| Атомарные счётчики, 2 балла | INCR; Lua атомарно обновляет событие, рейтинг и счётчик |
| Конфигурация/TTL, 2 балла | Spring Data Redis; кэш 5 минут, временные ZSET 2 часа; общий счётчик без TTL |

Ключи: `contents::{generation}:{id}` (кэш), `{cms:analytics}:events` (ZSET событий), `{cms:analytics}:ranking` (ZSET рейтинга), `{cms:analytics}:views:{id}` (счётчик), `:rate`, `:dedup:{id}:{hash}` и `:deleted:{id}` с тем же hash tag. Общий hash tag помещает ключи Lua в один Redis Cluster slot.

Просмотр имеет уникальный UUID; score события — Unix time в миллисекундах. Lua удаляет не более 256 событий с временем <= now - 60 минут за один вызов, уменьшая их вклад в рейтинг. При оставшемся backlog TOP/новый просмотр возвращает 503: повторный вызов обрабатывает следующую порцию, неточный рейтинг не выдаётся. Граница `(now-60m, now]`, без округления к часу. Общие просмотры при очистке окна не уменьшаются. EVICT не сканирует events: ZREM рейтинга, DEL счётчика, tombstone на 2 часа; старые события позднее убирает bounded PRUNE. Tombstone предотвращает поздний просмотр после удаления при работающем Redis.

Проверка после демо (подставьте реальный id вместо 1):

```shell
docker compose exec redis redis-cli ZREVRANGE '{cms:analytics}:ranking' 0 9 WITHSCORES
docker compose exec redis redis-cli GET '{cms:analytics}:views:1'
docker compose exec redis redis-cli --scan --pattern 'contents::*:1'
docker compose exec redis redis-cli TTL '{cms:analytics}:events'
docker compose exec postgres psql -U cms -d cms -c 'SELECT id, type, title, author_id FROM contents;'
```

Для найденного ключа кэша выполните `redis-cli TTL <ключ>`: после чтения около 300 секунд, событий/рейтинга после просмотра около 7200; -2 — отсутствие ключа, -1 — без срока. Сброс кэша и очистка аналитики — после SQL commit. Просмотры больше не блокируют SQL-строку и не держат соединение во время Redis-вызова; короткая проверка существования вынесена в отдельную транзакцию. Подробные ответы на замечания и отказные сценарии: [доработки](docs/review-fixes.md).

## Архитектура и ограничения

Controller → Service → Spring Data JPA Repository → PostgreSQL; RedisAnalytics инкапсулирует Lua; RedisCacheManager отвечает за кэш. Flyway V1 создаёт схему, Hibernate проверяет её, не пересоздавая. Пользователи, контент и упорядоченные эпизоды — в PostgreSQL, производные данные и кэш — в Redis.

Распределённой транзакции нет: если Redis недоступен после SQL delete, ошибка очистки аналитики логируется, возможен временный устаревший рейтинг; для production нужен outbox/retry. Кэш fail-soft: при ошибке карточка читается из PostgreSQL, успешные PUT/DELETE сохраняют 200/204. После ошибки namespace кэша меняется, запросы временно обходят Redis. Redis command/connect timeout по 300 мс; аналитика возвращает 503, максимум 8 одновременных операций без очереди. Redis maxmemory 128mb/noeviction: при OOM кэш пропускается, аналитика ошибается, данные PostgreSQL не теряются. Lua атомарен относительно других команд, но не откатывает предыдущие команды при runtime/OOM ошибке. Размер events ограничен 10000, PRUNE — 256 элементов, TOP — до 100, EVICT не сканирует окно. Часы экземпляров требуют синхронизации. Генерации кэша и карантин локальные: решение рассчитано на один экземпляр; для нескольких нужны согласованная инвалидация/версии. Загрузка файлов и модерация вне задания.

## Сборка и тестирование

Java 17, Maven 3.9+. Интеграционные тесты требуют настоящих PostgreSQL/Redis:

```shell
docker compose up -d postgres redis
mvn verify
```

Дополнительные проверки реального Redis включаются переменной:

```powershell
$env:REDIS_TEST_PORT='6379'
mvn verify
```

Linux: `REDIS_TEST_PORT=6379 mvn verify`. Для другой инфраструктуры: CMS_DB_URL, CMS_DB_USER, CMS_DB_PASSWORD, CMS_REDIS_HOST, CMS_REDIS_PORT. Настройки по умолчанию совпадают с Compose. JAR вне Docker: `java -jar target/multiformat-media-cms-1.0.0.jar --server.port=18080`.

Проверяются регистрация/Basic/BCrypt, CRUD, права автора, валидация, 64 конкурентных просмотра четырьмя workers, граница часа, TTL, bounded prune, dedup/rate/cap, bulkhead, SQL fallback, post-commit ошибки, метрики, N+1 и отсутствие занятого Hikari во время Redis. GitHub Actions выполняет mvn verify на настоящих сервисах; JaCoCo и результаты сохраняются артефактом.

Первоначальная версия 12.12 прошла 21 тест. Доработки 14.12 и актуальные результаты описаны в [протоколе](docs/review-fixes.md). Отчёт после mvn verify: target/site/jacoco/index.html; результаты: target/surefire-reports. Порог сборки — минимум 81% строк суммарно, это не показатель только unit-тестов.

## Сдача двух дисциплин

В обе формы прикладывается **одна ссылка на этот репозиторий**. Java — весь CMS, аутентификация, API, документация; NoSQL — Redis-рейтинг, кэш, счётчики и TTL. Отдельная MongoDB и второй проект не нужны.

