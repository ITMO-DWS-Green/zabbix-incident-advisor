# Как Zabbix Incident Advisor определяет источник сбоя

1 декабря 2026 года · [версия `main@2d2bd36`][main]

Advisor указывает, **какой сервис дежурному стоит проверить первым**, и показывает доказательства. Рейтинг считает Java-код по истории метрик, логам и зависимостям сервисов. LLM при включении получает готовый результат и формулирует комментарий. [Конвейер разбора][pipeline]

## От тревоги до диагноза

1. **Объединение проблем.** На хосте `orders` тег `depends_on` со значением `payments,database` означает, что он вызывает оба сервиса. На стенде скрипт выставляет теги из заранее заданной схемы. Проблемы на одном хосте или вдоль направленной цепочки вызовов могут образовать один инцидент. Обычное окно объединения — 60 секунд. У двух клиентов общей базы могут быть независимые сбои. Для объединения требуется дополнительная связь с инцидентом. [Схема стенда][setup] · [Правило объединения][merge]
2. **Сбор истории.** По умолчанию Advisor ждёт 60 секунд после появления инцидента и запрашивает историю. Начало окна — за 15 минут до первого события инцидента, конец — момент разбора. В выборку входят хосты с тревогами и соседи в радиусе двух связей в обе стороны. [Настройки][cfg] · [Сбор данных][context]
3. **Метрики.** При тревоге в 12:00 интервал 11:45–11:55 задаёт норму, а с 11:55 уже ищется сбой. Детектор оценивает тренд, медиану и разброс минимум по пяти точкам. При достаточной часовой истории учитывает сезонность. Отклонение подтверждают три последовательных измерения, вышедших в одну сторону за нормированный порог 3,5. Началом считается первая точка серии. [Детектор метрик][metric]
4. **Логи.** Похожие сообщения группируются в шаблоны с заменой ID, IP и чисел. В разбор попадают новые шаблоны и знакомые, участившиеся хотя бы в пять раз при трёх и более записях. Если таких нет, могут использоваться повторяющиеся `ERROR`. Признак получает хост, записавший сообщение. [Обработка логов][logs]

## Пример каскада

В тесте `gateway` вызывает `orders`, а `orders` обращается к `database`. [Исходные данные][example]

| Сервис | Первый признак | Сила отклонения | Итоговый балл |
|---|---:|---:|---:|
| `gateway` | 0 с | 100 | 0,193 |
| `orders` | +10 с | 80 | 0,372 |
| **`database`** | **+30 с** | **5** | **0,584** |

**Первой стоит база.** Её сбой объясняет симптомы двух вызывающих сервисов. Разница в 30 секунд укладывается в минутный допуск на время наблюдения.

Время первого признака даёт до 0,25 балла, самая сильная метрика — до 0,20, самый весомый шаблон логов — до 0,15. Если кандидат объясняет симптомы *n* зависимых сервисов, добавляется `0,40 × n / (n + 1)`. Если сбой самого кандидата объясняет его зависимость, вычитается 0,25. Балл определяет порядок проверки сервисов. [Расчёт рейтинга][rank]

## Ограничения и план спринта 3

| Где текущая версия может ошибиться | Что предстоит проверить |
|---|---|
| Первый сбой длился с 11:53 до 11:55, второй начался в 11:57. Поиск признаков второго начинается в 11:52 и захватывает ошибки первого. | После подтверждённого восстановления сохранять два ID. Показывать происхождение данных и связывать повторные эпизоды при наличии оснований. [#108][i108] |
| Если тревога запоздала, деградация могла занять всё окно расчёта нормы. | На 48-часовом сбое проверить повторный разбор и позднее обнаружение. Найти более ранний здоровый интервал либо сообщить, что надёжная норма неизвестна. [#109][i109] |
| Порог 5× пропускает часть устойчивых изменений. | Различать 50 → 100 ошибок в минуту при прежнем трафике, случайные 1 → 2 и рост ошибок пропорционально нагрузке. [#110][i110] |
| Без тегов теряются связи. Если база перестала отдавать телеметрию, ошибки могут остаться только у её клиентов. | Восстанавливать вызовы по адресным логам, дополнительно использовать трассировку. Проверить работу без `traceId` и отличать отказ базы от отказа пути одного клиента. [#14][i14] · [#111][i111] |
| Без доказательств хосты тревог получают по 0,1. Первым может оказаться хост по алфавиту. | Явно показывать один обоснованный источник, несколько гипотез или недостаток данных. [#112][i112] |

В опубликованной проверке каскада HTTP 5xx база заняла первое место у выбранного инцидента. В черновике критериев предложены пороги для серии прогонов — не менее 70% попаданий в первое место и 90% в тройку. К 18 декабря запланировано сравнение с первым триггером Zabbix и текущей версией алгоритма на независимых сценариях, включая пропуски и ошибочные уверенные ответы. [Результаты прогонов][report] · [Критерии #2][i2] · [Измеритель #15][i15] · [Приёмка #113][i113] · [Спринт 3][sprint]

[main]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/commit/2d2bd36458802cde2345cf38c6165846b8388ca0
[merge]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/service/analysis-ranking/src/main/java/ru/itmo/advisor/analysis/ranking/GraphWindowMergePolicy.java#L43-L88
[setup]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/infra/setup/setup.py#L37-L43
[context]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/service/app/src/main/java/ru/itmo/advisor/app/incident/ZabbixContextSource.java#L61-L139
[metric]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/service/analysis-metrics/src/main/java/ru/itmo/advisor/analysis/metrics/RobustDeviationDetector.java#L17-L84
[logs]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/service/analysis-logs/src/main/java/ru/itmo/advisor/analysis/logs/PatternLogEvidenceExtractor.java#L74-L115
[rank]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/service/analysis-ranking/src/main/java/ru/itmo/advisor/analysis/ranking/GraphEvidenceRanker.java#L25-L95
[example]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/service/analysis-ranking/src/test/java/ru/itmo/advisor/analysis/ranking/GraphEvidenceRankerTest.java#L18-L27
[report]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/docs/defense/sprint-2/03-results.csv
[cfg]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/service/app/src/main/resources/application.yml#L27-L45
[pipeline]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/blob/2d2bd36458802cde2345cf38c6165846b8388ca0/service/app/src/main/java/ru/itmo/advisor/app/incident/AnalysisService.java#L78-L95
[sprint]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/milestone/7
[i2]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2
[i14]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/14
[i15]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/15
[i108]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/108
[i109]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/109
[i110]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/110
[i111]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/111
[i112]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/112
[i113]: https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/113
