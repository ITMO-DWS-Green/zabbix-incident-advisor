# Дорожная карта

Команда разрабатывает расширение Zabbix за четыре спринта. Материалы первого спринта со своей системой мониторинга сохранены в [архиве](../archive/log-collector-sprint-1/README.md). Актуальный состав работ виден в [задачах GitHub](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues). Номер идеи в названии старой задачи соответствует исходной очереди из 25 идей.

| Спринт | Срок | Результат |
|---|---|---|
| 1 | 01.10–23.10 | Команда, требования, аналоги и инфраструктура в log-collector |
| 2 | до 27.11 | Сквозной путь от проблемы Zabbix до разбора и уведомления |
| [3](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/milestone/7) | до 18.12 | Готовый алгоритм определения источника, независимая проверка и опубликованные ограничения |
| [4](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/milestone/8) | до 22.01 | Карточка, интеграции, эксплуатационные доработки и защита на принятой версии |

**P1** обозначает обязательный результат спринта, **P2** — следующую по важности работу, **P3** — доработку с более низким приоритетом.

## Спринт 2 · до 27.11 · подготовка и сквозной путь
Исходная цель спринта — согласовать требования и архитектуру и довести проблему из Zabbix до Telegram с базовым разбором. Открытая работа по критериям [#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2) перешла в спринт 3, по нагрузке и хранению [#38](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/38) — в спринт 4.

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

## Спринт 3 · до 18 декабря · определение источника сбоя

Задача спринта — по доступной телеметрии назвать обоснованный источник, показать альтернативы или объяснить, каких данных не хватает. В `main` уже есть базовые детекторы и ранжирование ([#8](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/8), [#9](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/9), [#10](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/10)), объединение проблем ([#40](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/40)) и сбор карты по тегам ([#48](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/48)). Ниже — обязательные работы P1 по алгоритму MVP.

| Задача | Результат для приёмки |
|---|---|
| [#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2) Критерии | Метрики, знаменатели, допустимые ошибки, наборы настройки и независимой проверки фиксируются до подбора параметров |
| [#108](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/108) Эпизоды и происхождение данных | Два сбоя после восстановления имеют разные ID. Связь повторов имеет объяснение. Данные предыдущего эпизода отмечены, их вклад требует отдельного обоснования. Будущие события исключаются |
| [#14](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/14) Карта зависимостей | Направленные связи строятся из явных тегов и наблюдаемых вызовов. У каждого ребра есть происхождение. Путь без распределённой трассировки проверен |
| [#109](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/109) Устойчивая норма метрик | Норма опирается на проверенные здоровые интервалы. Длительный или поздно замеченный сбой, холодный старт и ограничение ответа Zabbix имеют явный исход |
| [#110](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/110) Рост ошибок в логах | Частота оценивается с учётом обычного разброса, числа наблюдений и доступных данных о трафике. Проверяется устойчивый двукратный рост |
| [#111](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/111) Косвенные доказательства | Ошибки независимых клиентов позволяют выдвинуть гипотезу о молчащей зависимости. Сбой одного пути и неоднозначный адрес имеют отдельные контрольные примеры |
| [#112](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/112) Рейтинг и неопределённость | API и штатный комментарий согласованно показывают один источник, несколько версий или недостаток данных, а также основания вывода |
| [#15](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/15) Измерение качества | Сценарный запуск, сопоставление со стендовой разметкой, сравнение с первым триггером и сохраняемый отчёт. Развитие уже открытого [PR #107](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/pull/107) |
| [#113](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/113) Итоговая проверка | Независимые прогоны принятой версии с исходными результатами, проверкой граничных случаев и разбором ошибок |

Критерии и сценарии ([#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2), [#15](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/15)) готовятся с начала спринта. Команды могут параллельно работать над эпизодами и графом, а также над метриками и логами на общих тестовых данных. После согласования форматов доказательств сводятся [#111](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/111) и [#112](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/112). Итоговый прогон [#113](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/113) использует одну закреплённую версию `main`.

Спринт завершён, когда на независимом наборе проверены и правильные локализации, и ошибочные уверенные ответы, пропуски и неопределённость. Отчёт содержит числители, знаменатели и время до готового результата. Предложенные 70% top-1 и 90% top-3 остаются черновыми порогами до решения по [#2](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/2). Если критерий провален, его исправление и повторная проверка входят в [#113](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/113). На защите спринта [#63](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/63) команда показывает измеренные результаты.

## Спринт 4 · до 22 января · применение результатов и защита

Вход спринта — версия и примеры разборов из [#113](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/113). Карточка, интеграции и экран точности используют сохранённые результаты алгоритма.

| Приоритет | Задачи | Что получает пользователь |
|---|---|---|
| P1 | [#42](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/42), [#7](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/7), [#43](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/43) | Страница с принятыми результатами прогонов, воспроизводимое демо и материалы к защите |
| P1 | [#34](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/34), [#82](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/82), [#83](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/83) | Рабочая конфигурация доступа, доступ к карточке из модуля и доставка комментария после временного сбоя Zabbix |
| P2 | [#13](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/13), [#16](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/16) | Карта и границы эпизодов в карточке, переход к связанному инциденту и публикация обоснованной связи «причина — симптом» в Zabbix |
| P2 | [#11](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/11), [#84](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/84), [#85](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/85) | Проверяемый пересказ через LLM, защита от параллельных повторных запусков и документация по фактическим возможностям |
| P3 | [#12](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/12), [#38](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/38) | Маскирование и аудит LLM, требования к нагрузке, хранению и эксплуатации |

Для встречи [#64](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/64) используются отчёт, ограничения и примеры, полученные в третьем спринте. Ссылки на исторические эпизоды в [#108](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/108) и поиск похожих разборов по всей истории в [#18](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/18) решают разные задачи.

## Дополнительные идеи вне обязательной приёмки MVP (метка `очередь 2`)
| Идея | Задача | Требование |
|---|---|---|
| 13. Оценка разбора инженером | [#21](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/21) | FR-17 |
| 10. Похожие прошлые инциденты | [#18](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/18) | FR-16 |
| 14. Выбор LLM, включая локальную | [#22](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/22) | FR-14 |
| 11. Новые типы ошибок в логах | [#19](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/19) | — |
| 12. Шумные триггеры | [#20](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/20) | — |
| 15. Черновик пост-мортема | [#23](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/23) | — |
| 16. Покрытие мониторинга | [#24](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/24) | — |

## После защиты
- Метка `очередь 3` — идеи 17–25 ([#25](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/25)–[#33](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/33)): тюнинг порогов, норма метрики и ML по группе метрик (FR-13), оценка влияния, группировка, новые триггеры, сводка за смену, подавление ожидаемых отклонений, виджет.
- Метка `эксплуатация` — [#35](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/35) и [#37](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/37). Боевая конфигурация [#34](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/34) входит в спринт 4, настройка хранения [#36](https://github.com/ITMO-DWS-Green/zabbix-incident-advisor/issues/36) уже реализована.
