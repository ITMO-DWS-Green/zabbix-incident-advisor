# Запуск и проверка стенда

Нужны Git, Docker и Docker Compose. Все команды ниже выполняются из корня репозитория, если не указано иное.

## Быстрый старт

```bash
docker compose --profile stand up -d --build
```

После завершения настройки стенда:

| Что | Где |
|---|---|
| Zabbix | http://localhost:8070 — Admin / zabbix → **Monitoring → Incident advisor** |
| Панель сбоев стенда | http://localhost:8090 |
| API сервиса | http://localhost:8095, заголовок `X-Advisor-Token: dev-ui-token` |
| БД сервиса | `localhost:5433`, advisor / advisor |

Чтобы проверить разбор: на панели стенда включите, например, `ERRORS_5XX` на `database`. Через минуту-две в Zabbix откроются проблемы, а в Incident advisor появятся их разборы.

Для передачи дежурства откройте **Monitoring → Incident advisor → Сводка за смену**. По умолчанию выбран период с 20:00 до 08:00 последней завершённой ночи по времени браузера. Границы можно изменить и нажать **Показать сводку**. Сначала показаны проблемы, которые следующий дежурный принял открытыми. Ниже — новые и закрытые за смену проблемы и ссылки на готовые разборы.

Без стенда — `docker compose up -d --build`.

## Самонаблюдение Advisor

При запуске `setup` импортирует [шаблон Incident Advisor by HTTP](../infra/setup/advisor-template.json) и привязывает его к хосту `incident-advisor`, в том числе без профиля `stand`. В другом Zabbix 7.0 импортируйте JSON через **Data collection → Templates → Import**, привяжите шаблон к хосту и задайте на хосте макрос `{$ADVISOR.URL}` без завершающего слеша. Адрес должен быть доступен с сервера Zabbix. В Compose это `http://advisor:8080`.

HTTP-агент опрашивает `/actuator/health` и `/actuator/advisor` каждые 10 секунд. Оба адреса доступны без токена, поэтому ограничьте сетевой доступ к ним. В **Monitoring → Latest data** выберите хост `incident-advisor`.

| Ключ | Что измеряет |
|---|---|
| `advisor.health` | Статус Actuator, в норме `UP` |
| `advisor.events` | Принятые через коннектор события, включая восстановления и повторные доставки, без догона |
| `advisor.analyses` | Успешно сохранённые разборы |
| `advisor.errors` | Ошибки разбора до публикации комментария |
| `advisor.analysis.duration` | Максимальное время успешного разбора в секундах, без ожидания в очереди и публикации |
| `advisor.connector.delay` | Максимальная задержка от времени события Zabbix до приёма запроса в секундах |

Счётчики обнуляются при перезапуске Advisor. Максимумы Micrometer вычисляются в скользящем окне и возвращаются к нулю при отсутствии новых измерений.

Чтобы проверить оповещение на тестовом стенде, дождитесь `UP` и выполните `docker compose stop advisor`. В **Monitoring → Problems** появится проблема высокой важности **Incident Advisor недоступен**. Триггер срабатывает при статусе, отличном от `UP`, или после минуты без данных с учётом интервала проверки `nodata()` до 30 секунд. Выполните `docker compose start advisor` и убедитесь, что после нового `UP` проблема закрылась.

## Покрытие мониторинга

В **Monitoring → Incident advisor → Покрытие** видны включённые элементы наблюдаемых хостов, доступных пользователю и сервису. На стенде в первом разделе у `gateway`, `orders`, `payments` и `database` видна метрика `testserver.rps`. Для сравнения, на `testserver.error_rate` у каждого из них настроен триггер. Список обновляется при открытии страницы и по ссылке **Обновить**.

Остальные разделы показывают хосты без поддерживаемого источника логов, элементы в состоянии «Не поддерживается» и хосты без входящих и исходящих связей на доступной карте Advisor. Проверка логов учитывает конфигурацию элементов, включая строковые и текстовые элементы с тегом `component: logs`.

У метрики без действующего триггера нажмите **Предпросмотр**. Advisor использует ожидаемые и фактические значения этой метрики из завершённых разборов за последние 30 дней. Если диапазоны нормы и сбоя разделяются, сервис выбирает порог между ними. Правило переходит в PROBLEM после трёх последовательных значений за порогом и возвращается в OK при первом нормальном значении.

Предпросмотр показывает выражение, число переходов в PROBLEM на доступной истории за семь дней, количество измерений и даты первого и последнего из них. Если истории или свидетельств из разборов мало, страница объяснит причину. Администратор с правами настройки хоста может нажать **Подтвердить и создать**. Сервис повторно проверит правило и покрытие элемента, затем создаст триггер важности «Предупреждение».

## LLM для текста разбора

По умолчанию LLM выключена (`ADVISOR_LLM_PROVIDER=stub`): разбор строится шаблоном, и данные не уходят наружу.

Для подключения NVIDIA через OpenRouter сохраните эти параметры в локальном `.env` рядом с `compose.yaml`. Добавьте свой ключ OpenRouter вместо `sk-or-...`.

```dotenv
ADVISOR_LLM_PROVIDER=openai
ADVISOR_LLM_BASE_URL=https://openrouter.ai/api/v1
ADVISOR_LLM_MODEL=nvidia/nemotron-3.5-lightning:free
ADVISOR_LLM_API_KEY=sk-or-...
```

Бесплатную Nemotron 3.5 Lightning в OpenRouter обслуживает NVIDIA. Для этого endpoint NVIDIA просит использовать данные без конфиденциальной и персональной информации. [Страница модели и условия использования](https://openrouter.ai/nvidia/nemotron-3.5-lightning:free).

Проверьте ключ и модель на синтетическом инциденте, затем запустите стенд.

```bash
python3 .github/scripts/check_openrouter.py
docker compose --profile stand up -d --build
```

В GitHub добавьте ключ в **Settings → Secrets and variables → Actions → Repository secrets** с именем `OPENROUTER_API_KEY`. После этого можно вручную запустить workflow **CI** с включённым параметром `openrouter_check`: он отправит синтетический инцидент в OpenRouter и проверит, что модель назвала `database` источником.

Или Groq:

```bash
ADVISOR_LLM_PROVIDER=openai \
ADVISOR_LLM_BASE_URL=https://api.groq.com/openai/v1 \
ADVISOR_LLM_MODEL=llama-3.1-8b-instant \
ADVISOR_LLM_API_KEY=<ключ Groq> \
docker compose --profile stand up -d --build
```

Локально, без внешнего API, можно поднять Ollama:

```bash
ADVISOR_LLM_PROVIDER=openai \
ADVISOR_LLM_MODEL=qwen2.5:3b \
docker compose --profile stand --profile ollama up -d --build
```

Профиль `ollama` в Compose запрашивает NVIDIA GPU. Модель задавайте явно: её имя используется и сервисом, и загрузчиком Ollama. Пример настроек — [`.env.example`](../.env.example), обоснование выбора — [сравнение LLM](llm/llm-comparison.md). Перед внешней LLM факты инцидента маскируются и журналируются в `llm_audit`, но провайдера всё равно надо включать осознанно.

## Проверки

Из корня репозитория:

```bash
(cd service && ./gradlew build)       # Java 21; интеграционные тесты требуют Docker
python3 infra/setup/e2e_test.py       # на поднятом Compose с --profile stand
python3 -m unittest discover -s .github/scripts -p 'test_*.py' -v
```

CI проверяет сборку Java и сквозную цепочку по затронутым путям. Python-тесты бота запускаются отдельно при изменениях его скриптов; они не отправляют сообщений и не требуют секретов.

## Сбросить стенд

Команда удаляет контейнеры и тома, включая данные обеих баз:

```bash
docker compose --profile stand --profile ollama down -v
```

[Настройки сервиса](configuration.md) · [API и контракты](architecture/modules.md) · [Разработка](development.md)
