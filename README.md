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

Скрипт регистрирует случайного пользователя, создаёт статью, видео и подкаст с эпизодом, читает статью дважды (кэш), записывает 3 просмотра статьи и 1 видео, показывает рейтинг/счётчик, обновляет статью и проверяет сброс кэша, удаляет подкаст. Статья и видео остаются для осмотра. URL медиа демонстрационные: сервер хранит ссылки, но не скачивает файлы.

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

Публичный GET детали сам не увеличивает просмотры: клиент отдельно вызывает POST /view. Попадание в кэш не теряет аналитику. Один POST — один просмотр; уникальные посетители не считаются. page >= 0, size и limit от 1 до 100. Рейтинг общий для статей, видео и подкастов: пример «топ-10 статей» реализован как топ-10 контента всех типов.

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

Ключи: `contents::{id}` (кэш), `{cms:analytics}:events` (ZSET событий), `{cms:analytics}:ranking` (ZSET рейтинга), `{cms:analytics}:views:{id}` (счётчик). Общий hash tag помещает ключи Lua в один Redis Cluster slot.

Просмотр имеет уникальный UUID; score события — Unix time в миллисекундах. Lua удаляет события с временем <= now - 60 минут, уменьшает их вклад в рейтинг, затем добавляет новый просмотр. Чтение top также очищает окно: старые просмотры исчезают даже без новых. Граница `(now-60m, now]`, без округления к календарному часу. Общие просмотры при очистке окна не уменьшаются.

Проверка после демо (подставьте реальный id вместо 1):

```shell
docker compose exec redis redis-cli ZREVRANGE '{cms:analytics}:ranking' 0 9 WITHSCORES
docker compose exec redis redis-cli GET '{cms:analytics}:views:1'
docker compose exec redis redis-cli TTL 'contents::1'
docker compose exec redis redis-cli TTL '{cms:analytics}:events'
docker compose exec postgres psql -U cms -d cms -c 'SELECT id, type, title, author_id FROM contents;'
```

TTL кэша после чтения около 300 секунд, событий/рейтинга после просмотра около 7200; -2 означает отсутствие ключа, -1 — без срока. После изменения кэш сбрасывается по успешному SQL commit, после удаления удаляется аналитика. PostgreSQL row locks согласуют параллельные просмотр и удаление.

## Архитектура и ограничения

Controller → Service → Spring Data JPA Repository → PostgreSQL; RedisAnalytics инкапсулирует Lua; RedisCacheManager отвечает за кэш. Flyway V1 создаёт схему, Hibernate проверяет её, не пересоздавая. Пользователи, контент и упорядоченные эпизоды — в PostgreSQL, производные данные и кэш — в Redis.

Распределённой транзакции нет: если Redis недоступен после SQL delete, ошибка очистки пишется в журнал, возможен временный устаревший рейтинг. Для production нужен outbox/retry. Память точного рейтинга O(просмотров за час); очистка обходит истёкшие события, для большого трафика нужны агрегаты и порционная очистка. Это рекомендации по популярности, не персональная ML-модель. Используются часы сервера; несколько экземпляров требуют синхронизации времени. При недоступном Redis операции с кэшем/аналитикой возвращают ошибку. Загрузка файлов, модерация и подтверждение email вне задания.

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

Проверяются регистрация/Basic/BCrypt, CRUD всех типов, права автора, валидация, ошибки, 64 параллельных просмотра, граница часа, TTL, очистка рейтинга, кэш и инвалидация, ошибка cleanup. GitHub Actions поднимает настоящие сервисы и выполняет mvn verify; JaCoCo HTML/XML и результаты сохраняются артефактом.

Локальная проверка 12.12.2026: **21 тест, 0 ошибок, 0 пропусков**. JaCoCo: **187/191 строк (97,91%)** суммарно unit/component + integration; это не показатель только unit-тестов. Отчёт: target/site/jacoco/index.html; результаты: target/surefire-reports. Реальный HTTP-сценарий scripts/demo.ps1 прошёл.

## Сдача двух дисциплин

В обе формы прикладывается **одна ссылка на этот репозиторий**. Java — весь CMS, аутентификация, API, документация; NoSQL — Redis-рейтинг, кэш, счётчики и TTL. Отдельная MongoDB и второй проект не нужны.

