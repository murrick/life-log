# LifeLog Receiver · REST API v1

Локальный кандидат B07-A-R01. База Android 6c29832e36ccc47561aa7a7bc75a4f0a61f0d96d. Receiver работает отдельным процессом. Действующие VPS и конфигурация доступа не затрагиваются.

## Transport и область доступа

Используется HTTPS с TLS 1.2 или новее. По умолчанию слушается 127.0.0.1:9443. Все маршруты, кроме GET /api/v1/health, требуют HTTP Basic с login и паролем, а также заголовок X-Device-ID с UUID зарегистрированного устройства. Учётные данные определяют владельца. Тело запроса не принимает поля владельца и устройства. Один пользователь может иметь несколько устройств. Устройство принадлежит только одному пользователю.

JSON кодируется UTF-8. UUID канонические в нижнем регистре с дефисами. UTC в форме YYYY-MM-DDTHH:MM:SS[.ffffff]Z. Порядок полей JSON и пробелы не влияют на идемпотентность; значения полей, строки временных меток и порядок массивов сохраняют значение. Неизвестные поля и повторные JSON-ключи отклоняются. Числа координат и размеров — неотрицательные целые в диапазоне signed 64-bit, где указано требование положительного значения. Content-Length обязателен для PUT. Chunked transfer и Expect: 100-continue не используются.

| Маршрут | Результат |
| --- | --- |
| GET /api/v1/health | 200 и {"status":"OK"}, проверка работоспособности HTTP listener |
| GET /api/v1/me | 200 и user_id, login, display_name, status, created_at, quota_bytes, device_id |
| PUT /api/v1/objects/{uuid} | 201 при первой записи, 200 для идентичного повтора, ACK ниже |
| GET /api/v1/objects/{uuid}/status | 200 с ACK завершённого объекта, 404 для отсутствующего, чужого или незавершённого |
| PUT /api/v1/events/{uuid}/revisions/{revision} | Положительная десятичная revision без ведущего нуля. 201 или 200; id, revision, status, stored_at |
| PUT /api/v1/observations/{uuid} | 201 или 200; id, status, stored_at |
| GET /api/v1/usage | 200 и stored_bytes, reserved_bytes, quota_bytes в байтах текущего пользователя |

User Descriptor имеет состояния ACTIVE и DISABLED. Отключённая запись отклоняется на всех закрытых маршрутах. Управление пользователями и устройствами выполняется локальной CLI при остановленном Receiver.

## Audio PUT

multipart/form-data с boundary из 1–70 ASCII-символов. Порядок частей строгий. Первая часть descriptor, Content-Type application/json, лимит 16 КиБ. Вторая file, Content-Type из descriptor либо application/octet-stream. MIME разделители используют CRLF. Клиентское имя файла игнорируется. Пreamble, дополнительные части и epilogue отклоняются. От файла принимается ровно size_bytes, затем завершающая граница. Аудио хранится исходными байтами. Проверка размера и SHA‑256 не декодирует аудио и не устанавливает фактический кодек.

Общие обязательные поля:

| Поле | Тип / ограничение |
|---|---|
| schema_version | целое 1 |
| source | CAPTURE или MANUAL_IMPORT |
| format | строка с 1–32 строчными ASCII-символами из набора a–z, 0–9, точка, дефис, плюс, подчёркивание, с буквенно-цифровым началом. Примеры ogg-opus, wav |
| media_type | audio/ и строчное ASCII-имя MIME-подтипа |
| size_bytes | положительное целое, не выше лимита источника |
| sha256 | 64 шестнадцатеричных символа нижнего регистра |
| start_utc, end_utc | для CAPTURE две обязательные UTC-метки, для MANUAL_IMPORT каждое поле может быть null. Если обе метки известны, конец не раньше начала |

Для CAPTURE дополнительно обязательны session_id и span_id как UUID, start_frame, положительные frame_count и sample_rate_hz. Полуоткрытый диапазон кадров задаётся относительно span. Для MANUAL_IMPORT этих пяти полей нет. Неизвестные временные координаты записи сохраняются как null. Отдельное поле stored_at в ACK указывает время фиксации на сервере. Лимиты по умолчанию — 64 МиБ для CAPTURE, 512 МиБ для MANUAL_IMPORT. Оба конфигурируются параметрами запуска.

ACK объекта:

    {
      "object_id": "46b5bc7b-7005-4fad-9c15-132c153ec794",
      "status": "STORED",
      "sha256": "<64 lowercase hex characters>",
      "size_bytes": 100,
      "stored_at": "2026-12-14T09:00:02.000000Z"
    }

UUID локален для владельца. Идентичность повтора включает descriptor и проверку входящих байтов. Повтор возвращает исходный ACK. Одновременный идентичный PUT до окончания первого получает UPLOAD_IN_PROGRESS и может быть повторён. Успешный ACK возможен после проверки фактического размера и SHA‑256, fsync файла, переименования в пределах одной ФС, fsync каталога и коммита SQLite в режиме synchronous=FULL. Перед повторным ACK через GET status или идентичный PUT Receiver потоково сверяет размер и SHA‑256 сохранённого файла. Недоступный файл или несовпадение возвращают HTTP 503 STORED_FILE_UNAVAILABLE. Файл и его запись в индексе сохраняются для диагностики. Проверка выполняется по запросу для одного объекта.

Резерв размера создаётся в BEGIN IMMEDIATE до записи на диск. Он покрывает полный объявленный размер промежуточного файла. Конкурентные загрузки учитывают обе категории usage. Незаконченные записи после старта удаляются из резерва вместе с относящимися к ним промежуточными файлами. Уже принятые объекты не удаляются. Один процесс на приватный каталог обеспечивается файловой блокировкой.

## События и наблюдения

application/json до 16 КиБ. Обязательные поля schema_version (1), kind, start_utc, end_utc. Для метаданных end_utc может быть null, если конец неизвестен. Необязательное audio_refs — массив до 128 элементов. Каждый элемент содержит object_id и, по необходимости, одновременно start_frame и положительный frame_count для полуоткрытого диапазона внутри этого аудиообъекта.

Для события kind принимает OPEN, PROVISIONAL_END, RESUMED, CLOSED, INCOMPLETE. Наблюдения допускают NON_SPEECH, UNKNOWN, STORAGE_DENIED, OFF, CAPTURE_GAP, DOWNSTREAM_LOSS, SPEECH, FALLBACK_UNKNOWN, AUDIO_UNAVAILABLE и QUOTA. Это сохранение заявленного клиентом состояния. Receiver не интерпретирует его аналитически.

Ревизии могут поступать вне порядка и хранятся неизменяемо по (владелец, ID события, revision). Наблюдение неизменяемо по (владелец, ID наблюдения). Ссылки всегда принадлежат области того же владельца. Отсутствие аудио на момент записи допустимо. Запись ссылки не создаёт аудиофайл и не предоставляет доступа к чужому объекту.

## Машинные ошибки

Тело ошибки имеет вид {"error":"CODE"}. Причина не содержит данные запроса.

| HTTP | Коды |
| --- | --- |
| 400 | INVALID_UUID, INVALID_REVISION, INVALID_DESCRIPTOR, UNSUPPORTED_SCHEMA, INVALID_JSON, INVALID_MULTIPART, INCOMPLETE_BODY, DUPLICATE_HEADER, TRANSFER_ENCODING_UNSUPPORTED |
| 401 | INVALID_CREDENTIALS. Ответ содержит WWW-Authenticate |
| 403 | USER_DISABLED, DEVICE_NOT_ALLOWED |
| 404 | ROUTE_NOT_FOUND, OBJECT_NOT_FOUND |
| 409 | OBJECT_CONFLICT, UPLOAD_IN_PROGRESS, METADATA_CONFLICT |
| 411 | LENGTH_REQUIRED |
| 413 | BODY_TOO_LARGE, DESCRIPTOR_TOO_LARGE, FILE_TOO_LARGE |
| 415 | INVALID_CONTENT_TYPE, AUDIO_TYPE_MISMATCH |
| 422 | SIZE_MISMATCH, HASH_MISMATCH |
| 429 | AUTH_RATE_LIMIT |
| 431 | HEADERS_TOO_LARGE |
| 503 | AUTH_BUSY, STORAGE_OR_TRANSPORT_ERROR, STORED_FILE_UNAVAILABLE |
| 507 | QUOTA_EXCEEDED, RECORD_LIMIT |

Ошибки синтаксиса HTTP и неподдержанные методы получают HTTP_REQUEST_REJECTED с соответствующим кодом HTTP. При заполнении всех рабочих слотов входящее соединение закрывается до TLS. После раннего отказа обрабатываемый остаток уже начатого тела кратковременно считывается без записи на диск, чтобы доставить код ошибки при закрытии TCP.

## Ограничения ресурсов

До восьми одновременных соединений, очередь listen 16, буфер файла 64 КиБ на соединение. Таймер начала запроса и TLS — 15 с, отсутствие данных на сокете ограничено 10 с, полная длительность API-запроса по умолчанию 1800 с. Не более двух параллельных scrypt-проверок. После восьми неуспешных попыток от одного сетевого IP в 60-секундном окне последующие запросы получают 429 до окончания окна. Таблица ограничена 1024 адресами и живёт в RAM. Запросы с одного IP за NAT делят лимит. Лимиты подключения и запроса не служат квалификацией поведения под распределённой нагрузкой.

По умолчанию 5 ГиБ аудио на пользователя, отдельно не более 100 000 строк объектов и 100 000 строк событийных ревизий/наблюдений на пользователя. Метаданные имеют собственный лимит записи. Пароли, Authorization и содержимое запросов исключены из журналов. Хеш — scrypt с N=32768, r=8, p=1, отдельной случайной 16-байтовой солью и 32-байтовым результатом. Argon2id не подключён, чтобы сохранить офлайн-сборку без зависимостей.

## Локальный запуск

Python 3.10+ с системными SQLite, SSL и scrypt. Команды выполнять из корня checkout. Для тестового запуска с одноразовым сертификатом и отдельными credentials:

    work=$(mktemp -d)
    openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=localhost \
      -addext subjectAltName=DNS:localhost -keyout "$work/key.pem" -out "$work/cert.pem"
    chmod 600 "$work/key.pem"
    python3 -m receiver.server --root "$work/store" create-user demo "Local demo"
    device=$(python3 -m receiver.server --root "$work/store" add-device demo)
    printf 'Device ID %s\n' "$device"
    python3 -m receiver.server --root "$work/store" serve --cert "$work/cert.pem" --key "$work/key.pem"

В другом терминале с теми же work и device. Curl запрашивает пароль интерактивно:

    curl --cacert "$work/cert.pem" --user demo -H "X-Device-ID: $device" \
      https://localhost:9443/api/v1/me
    curl --cacert "$work/cert.pem" --user demo -H "X-Device-ID: $device" -X PUT \
      -F 'descriptor=<descriptor.json;type=application/json' \
      -F 'file=@synthetic.opus;type=audio/ogg' \
      "https://localhost:9443/api/v1/objects/$object_uuid"

Для отключения учётной записи после штатной остановки сервера:

    python3 -m receiver.server --root "$work/store" set-status demo DISABLED

Квалификация: python3 -m unittest -v receiver.test_receiver. Нужны openssl и ffmpeg только для тестов. Используются синтетические WAV и Ogg/Opus, отдельные временные каталоги и loopback HTTPS.

## Runtime для Антверпена

Один процесс Python со стандартными модулями HTTP, TLS и SQLite снижает количество служб и локальных зависимостей. Ограничения одновременных соединений и проверок пароля важнее номинального размера процесса на 2 vCPU и примерно 2 ГиБ RAM. На одну проверку scrypt приходится около 32 МиБ рабочей памяти, одновременно допускаются две. Аудиобуфер ограничен на соединение независимо от размера файла. SQLite сериализует только короткие операции индекса, длительная запись файла выполняется вне транзакции. Измерений ёмкости, нагрузочных испытаний и VPS-развёртывания на этом этапе нет.
