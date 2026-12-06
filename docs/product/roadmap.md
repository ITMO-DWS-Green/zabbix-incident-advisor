# Дорожная карта

Команда разрабатывает расширение Zabbix за четыре спринта. Материалы первого спринта со своей системой мониторинга сохранены в [архиве](../archive/log-collector-sprint-1/README.md). Актуальный состав работ виден в [задачах GitHub](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues). Номер идеи в названии старой задачи соответствует исходной очереди из 25 идей.

| Спринт | Срок | Результат |
|---|---|---|
| 1 | 01.10–23.10 | Команда, требования, аналоги и инфраструктура в log-collector |
| 2 | до 27.11 | Сквозной путь от проблемы Zabbix до разбора и уведомления |
| [3](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/milestone/7) | до 18.12 | Улучшенный алгоритм определения источника с независимой проверкой; основные возможности: мессенджеры и LLM |
| [4](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/milestone/8) | до 22.01 | Карточка, страница точности, эксплуатационные доработки и защита на принятой версии |

**P1** обозначает обязательный результат спринта, **P2** — следующую по важности работу, **P3** — доработку с более низким приоритетом.

## Спринт 2 · до 27.11 · подготовка и сквозной путь
Исходная цель спринта — согласовать требования и архитектуру и довести проблему из Zabbix до Telegram с базовым разбором. Открытая работа по критериям [#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2) перешла в спринт 3; нефункциональные требования [#38](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/38) закрыты в milestone «Спринт 4».

Сделано в каркасе: стенд одной командой, клиент API, приём коннектора, карта связей по тегам, базовый разбор и комментарий в Zabbix, БД и приём разметки, модуль интерфейса, карточка с таймлайном ([#44](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/44)–[#52](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/52)).

| # | Задача | Приоритет | Что |
|---|---|---|---|
| 1 | [#1](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/1) | P1 | Пересогласовать требования с заказчиком |
| 2 | [#3](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/3) | P1 | Ревью архитектуры каркаса всей командой |
| 3 | [#6](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/6) | P1 | Логи test-server в Zabbix |
| 4 | [#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2) | P1 | Критерии приёмки и метрики успеха |
| 5 | [#4](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/4) | P1 | Тест-план для TDD |
| 6 | [#17](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/17) | P2 | Оповещение с разбором в Telegram (FR-08, идея 9) |
| 7 | [#40](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/40) | P2 | Объединение проблем в инцидент (FR-04) |
| 8 | [#5](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/5) | P2 | Выбор LLM и правила работы с данными |
| 9 | [#38](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/38) | P3 | Нефункциональные требования |
| 10 | [#41](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/41) | P3 | Догон пропущенных событий |
| 11 | [#39](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/39) | P3 | test-server отправляет в сервис только разметку |

## Спринт 3 · до 18 декабря · алгоритм и основные возможности

На встрече с заказчиком после защиты спринта 2 решили вести спринт по двум направлениям:
1. **Алгоритм** — разобраться в работе определения источника и улучшить его (Евгений Матеюк, Роман Макеев).
2. **Основные возможности** — довести подключение мессенджеров и LLM (Вячеслав Ищенко, Михаил Бочаров).

Задачи по LLM ([#11](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/11), [#12](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/12), [#22](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/22)) перенесены сюда из спринта 4. Критерии приёмки [#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2) и итоговая проверка [#113](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/113) связывают оба направления.

### Алгоритм определения источника

| Задача | Приоритет | Кто | Результат | Статус |
|---|---|---|---|---|
| [#108](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/108) Эпизоды и происхождение данных | P1 | Евгений | Разные сбои — разные эпизоды, данные прошлого эпизода помечены | сделано |
| [#14](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/14) Карта зависимостей | P1 | Евгений | Направленные связи из тегов, адресных логов и span, у ребра есть происхождение | сделано |
| [#110](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/110) Рост ошибок в логах | P1 | Роман | Значимый рост, включая двукратный, с поправкой на трафик | сделано |
| [#111](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/111) Косвенные доказательства | P1 | Роман | Молчащая зависимость по ошибкам клиентов | сделано |
| [#109](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/109) Устойчивая норма метрик | P1 | Евгений | Норма по здоровым интервалам, явный исход для длительного сбоя и пропусков истории | в работе |
| [#121](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/121) Локализация на разных топологиях | P1 | Роман | Вывод не зависит от имён и порядка хостов; разбор 50 кейсов | в работе |
| [#112](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/112) Рейтинг и неопределённость | P1 | Роман | Один источник, несколько версий или «недостаточно данных» — согласованно в API и комментарии | в работе |
| [#19](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/19), [#20](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/20), [#24](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/24) Новые ошибки в логах, шумные триггеры, покрытие мониторинга | P2 | Евгений | Дополнительные сигналы для разбора и инженера | на ревью |

### Мессенджеры и LLM

| Задача | Приоритет | Кто | Результат | Статус |
|---|---|---|---|---|
| [#127](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/127) Доставка в настоящий Telegram | P1 | Вячеслав | Разбор реального сбоя приходит в чат команды, настройка по инструкции | в работе |
| [#11](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/11) Объяснение с проверкой фактов | P1 | Михаил Бочаров | Пересказ разбора через LLM без выдуманных фактов | в работе |
| [#22](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/22) Выбор LLM, включая локальную | P1 | Михаил Бочаров | Провайдер выбирается в настройках, локальная модель поддержана | в работе |
| [#12](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/12) Маскирование и журнал LLM | P2 | — | Маскирование данных и журнал запросов видны и проверены | запланировано |
| [#128](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/128) Второй мессенджер | P2 | — | Мессенджер согласован с заказчиком, разбор приходит и туда | запланировано |

### Качество и приёмка

| Задача | Приоритет | Кто | Результат | Статус |
|---|---|---|---|---|
| [#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2) Критерии приёмки | P1 | Михаил Катан | Метрики, пороги, знаменатели и наборы сценариев согласованы до подбора параметров | на согласовании |
| [#15](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/15) Измерение качества | P1 | Вячеслав | Прогон плейбуков, сравнение с первым триггером, сохраняемый отчёт | в работе |
| [#113](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/113) Итоговая проверка | P1 | Вячеслав | Независимые прогоны закреплённой версии `main` с разбором ошибок | после заморозки алгоритма |
| [#83](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/83) Комментарий при недоступности Zabbix | P1 | Михаил Катан | Разбор не теряется, если Zabbix временно недоступен | в работе |

Спринт завершён, когда на независимом наборе сценариев измерены правильные локализации, ошибочные уверенные ответы, пропуски и неопределённость, а разбор с пересказом LLM доходит до настоящего Telegram-чата. Пороги 70% top-1 и 90% top-3 остаются черновыми до решения по [#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2). На защите спринта [#63](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/63) команда показывает измеренные результаты.

## Спринт 4 · до 22 января · применение результатов и защита

Вход спринта — версия и примеры разборов из [#113](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/113). Карточка и экран точности используют сохранённые результаты алгоритма.

| Приоритет | Задачи | Что получает пользователь |
|---|---|---|
| P1 | [#42](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/42), [#7](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/7), [#43](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/43) | Страница с принятыми результатами прогонов, воспроизводимое демо и материалы к защите |
| P1 | [#34](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/34), [#82](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/82) | Рабочая конфигурация доступа и доступ к карточке из модуля |
| P2 | [#13](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/13), [#16](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/16) | Карта и границы эпизодов в карточке, связь «причина — симптом» в Zabbix |
| P2 | [#85](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/85) | Документация по фактическим возможностям |

Для встречи [#64](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/64) используются отчёт, ограничения и примеры из третьего спринта.

## Дополнительные идеи вне обязательной приёмки MVP (метка `очередь 2`)
| Идея | Задача | Требование |
|---|---|---|
| 13. Оценка разбора инженером | [#21](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/21) | FR-17 |
| 10. Похожие прошлые инциденты | [#18](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/18) | FR-16 |
| 15. Черновик пост-мортема | [#23](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/23) | — |

Идеи 11, 12, 14 и 16 ([#19](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/19), [#20](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/20), [#22](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/22), [#24](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/24)) взяты в спринт 3.

## После защиты
- Метка `очередь 3` — идеи 17–25 ([#25](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/25)–[#33](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/33)): тюнинг порогов, норма метрики и ML по группе метрик (FR-13), оценка влияния, группировка, новые триггеры, сводка за смену, подавление ожидаемых отклонений, виджет.
- Метка `эксплуатация` — [#35](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/35) и [#37](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/37). Боевая конфигурация [#34](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/34) входит в спринт 4, настройка хранения [#36](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/36) уже реализована.
