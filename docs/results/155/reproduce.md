# Как проверить измерения №155

## Пересчёт сохранённых ответов

Из корня репозитория, Python 3.11+ со стандартной библиотекой. Скрипт читает только файлы в этой папке, проверяет полноту серии и заново строит таблицы. Сверка контрольных сумм выполняется после пересчёта.

```sh
python3 -B docs/results/155/summarize.py
(cd docs/results/155 && shasum -a 256 -c SHA256SUMS)
```

### Как проверить пересчёт каскадов

В [faults.csv](faults.csv) отберите `expectedCascade=True`. Из 16 строк сгруппируйте по `injection` и посчитайте значения `True` в столбцах `timelyTop1` и `timelyTrigger`. Знаменатель каждой доли равен числу строк в группе. `False` в `expectedCascade` обозначает локальный сбой основной серии, пустое значение — дополнительный прогон. `firstDoneHosts` показывает хосты событий к моменту первого ответа и не влияет на отбор.

В [summary.json](summary.json) итог хранится в `cascades.total`, разрез по типу — в `cascades.byInjection`, локальные сбои — в `nonCascades`. Поле `timely` считает правильные первые ответы за ≤180 с, `timelyTrigger` — правильные первые сигналы за тот же срок. Время в `ready` рассчитано по всем доступным разборам группы. [Уточнение протокола](protocol.md#уточнение-от-18-декабря-2026-года) объясняет изменение знаменателя.

## Проверка привязки штатным оценщиком

При превышении лимита 4 МиБ `POST /api/evaluation/runs` возвращает HTTP 400. В этом случае делим полуинтервал по времени старта среднего инцидента среди различных времён старта и повторяем для обеих половин. В `parts` сохраняем исходные снимки со всеми ID. В `snapshot` с `id=null` объединяем входы. Пересекающиеся метки дедуплицируем по паре `scenarioId, faultId`, каждый инцидент берём один раз. Время создания — время последней части. Оценщик получает все входы сразу, чтобы не потерять кандидатов на границе частей. Сложение итогов частей дало бы повторный зачёт. При HTTP 413 от живого API оставляем `liveError` и не считаем эту строку в статистике живого API.

Для независимой сверки всех полей `snapshot.report`, включая обычные окна без разбиения, нужны JDK 21 и JAR Advisor из указанной ревизии. [Evaluate.java](Evaluate.java) вызывает преобразователь входов и `TimeOverlapEvaluator` из этой сборки. Из корня репозитория в отдельной оболочке выполните

```sh
report="$PWD/docs/results/155"
work=$(mktemp -d)
git clone . "$work/advisor"
git -C "$work/advisor" switch --detach 8bd7572725728b4cc5090f9ffa94337580909ae6
(cd "$work/advisor/service" && ./gradlew --max-workers=2 :app:bootJar)
cd "$work"
jar xf advisor/service/app/build/libs/app-0.1.0-SNAPSHOT.jar BOOT-INF/lib BOOT-INF/classes
javac -proc:none -cp 'BOOT-INF/classes:BOOT-INF/lib/*' -d . "$report/Evaluate.java"
python3 -B "$report/summarize.py" --replay
```

## Новый замер на отдельном стенде

Нужны Git, Docker Compose с поддержкой `!override`, curl и jq. Используйте отдельный проект с пустыми томами и без параллельных инъекций. Один из сценариев перезапускает payments. Предполагаются штатные тестовые настройки Compose без переменных, переопределяющих трафик, токены или параметры анализа. Публикуемые порты случайные и доступны только локально.

```sh
report="$PWD/docs/results/155"
work=$(mktemp -d)
git clone . "$work/advisor"
git -C "$work/advisor" switch --detach "$(jq -r .advisor "$report/versions.json")"
git clone https://github.com/ITMO-DWS-Green/test-server.git "$work/stand"
git -C "$work/stand" switch --detach "$(jq -r .testServer "$report/versions.json")"
docker build -t acceptance155/test-server:d7c9de5 "$work/stand"
docker build -t acceptance155/advisor:8bd7572 "$work/advisor/service"
cd "$work/advisor"
export COMPOSE_PROJECT_NAME="repro155-$$"
compose155() {
  docker compose --env-file /dev/null --profile stand -f compose.yaml -f "$report/compose.override.yaml" "$@"
}
compose155 up -d --no-build --wait
compose155 exec -T advisor-db psql -v ON_ERROR_STOP=1 -U advisor -d advisor < "$report/journal.sql"
gateway="http://$(compose155 port gateway 8080)"
advisor="http://$(compose155 port advisor 8080)"
token="X-Advisor-Token: ${ADVISOR_UI_TOKEN:-dev-ui-token}"
curl -fsS -H "$token" "$advisor/api/info"
```

В исходной серии JAR были смонтированы поверх локальных образов только для чтения. Фактические хеши JAR и четырёх JSON — в [versions.json](versions.json), образы, JVM, триггеры и параметры — в [environment.json](environment.json). Команды выше пересобирают приложения из тех же ревизий. Повторный запуск даст другие ID и может дать другое время срабатывания. Для точного пересчёта исходной серии используйте сохранённые данные. SQL добавляет только измерительные таблицы и триггеры в БД этого стенда.

По ходу исходной серии шлюз перезапустился во время первой попытки `two-incidents`. Для повторения условий полных запусков перед окном 04 увеличьте лимит контейнеров, на которых будет MEMORY_LEAK, **после** старта JVM. В исходной серии для этого использовался `docker update`. Проверьте прежнее время старта и новый лимит в байтах. После CRASH порт payments на хосте может измениться, проверяйте его заново через `compose155 port payments 8080`.

```sh
docker update --memory 640m "$(compose155 ps -q gateway)" "$(compose155 ps -q orders)"
docker inspect --format '{{.Name}} {{.HostConfig.Memory}} {{.State.StartedAt}}' \
  "$(compose155 ps -q gateway)" "$(compose155 ps -q orders)"
```

### Одно окно

Соблюдайте [протокол](protocol.md) прогрева, порядка, длительности и разделения запусков. Перед каждым окном проверьте `GET /chaos/status` на всех четырёх сервисах, отсутствие активных триггеров по ним и завершение предыдущих разборов. Шлюз должен быть свободен по `GET /chaos/playbooks/current`. Запускать плейбук можно только один раз за попытку.

```sh
utc155() { python3 -c 'from datetime import datetime, timezone; print(datetime.now(timezone.utc).isoformat(timespec="microseconds"))'; }
name=cascade-database
start=$(utc155)
scenario=$(curl -fsS -X POST "$gateway/chaos/playbooks/$name/run" | jq -er .scenarioId)
curl -fsS "$gateway/chaos/playbooks/current"
```

Дождитесь `running=false`, всех шагов и всех строк `fault_label` для этого `scenarioId`. Отсчитайте 125 секунд от максимального `ended_at`, дождитесь закрытия проблем и окончания разборов, через 12 секунд повторите проверку. Для здорового контроля вместо POST плейбука и ожидания восстановления задайте `name=control`, запишите `start` и выполните `sleep 180`.

```sh
end=$(utc155)
if [ "$name" = control ]; then
  end=$(python3 -c 'from datetime import datetime, timedelta; import sys; print((datetime.fromisoformat(sys.argv[1]) + timedelta(seconds=180)).isoformat())' "$start")
fi
snapshot155() {
  window=$(jq -nc --arg from "$1" --arg to "$2" '{from:$from,to:$to}')
  if ! created=$(curl -fsS -H "$token" -H 'Content-Type: application/json' -d "$window" \
      "$advisor/api/evaluation/runs"); then
    echo "Проверьте ошибку. При превышении 4 МиБ разбейте это же окно без повторной инъекции." >&2
    return 1
  fi
  id=$(printf '%s' "$created" | jq -er '.id | select(length > 0)') || return 1
  saved=$(curl -fsS -H "$token" "$advisor/api/evaluation/runs/$id") || return 1
  printf '%s\n' "$saved" > "$work/$id.json"
}
snapshot155 "$start" "$end"
if [ "$name" != control ]; then
  if live=$(curl -fsS -H "$token" "$advisor/api/evaluation?scenarioId=$scenario"); then
    printf '%s\n' "$live" > "$work/$scenario-live.json"
  else
    echo "Зафиксируйте ошибку живого API для $scenario отдельно от снимков." >&2
  fi
fi
```

При превышении лимита выполните только `snapshot155 "$start" "$mid"` и `snapshot155 "$mid" "$end"` с границей `mid`, выбранной по правилу выше. Сохраните исходные времена. Не запускайте плейбук заново.

Снимок хранит входы оценщика и результаты на момент запроса. Для первого ответа дополнительно выберите из `measurement155` по каждому ID строки `status='DONE'` до `createdAt` снимка по возрастанию `seq`. Первая строка даёт исходное решение, остальные показывают пересчёты. Сопоставьте итоговые связи `incident_problem.event_id` с `event.get` по `eventid` (PROBLEM, `source=0, object=0, value=1`, с хостами, тегами и комментариями). Сохраните время с `clock` и `ns`, событие восстановления по `r_eventid` и первый комментарий с префиксом `[incident-advisor]`. Пример структуры экспорта — [первый каскад](runs/02-cascade-database.json). Переносите только данные измерений, без конфигурации доступа.

После всех окон остановите только созданный проект командой `compose155 stop`.
