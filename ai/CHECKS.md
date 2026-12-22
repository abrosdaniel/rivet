# Проверки проекта

Из корня репозитория запустите `./gradlew build` или `gradlew.bat build` в Windows. Для служебных сценариев используйте `python -m unittest discover -s rivet/tooling/tests` после установки зависимостей.

| Что изменилось | Дополнительные проверки |
| --- | --- |
| API | [Контракты и интеграции](../docs/development/api-testing.md) |
| Интерфейс | [UI Kit](../docs/development/ui-kit.md) и [игровой сценарий](../CONTRIBUTING.md#локальная-проверка-вложенных-окон) |
| Данные | [Восстановление из копии](../CONTRIBUTING.md#проверка-резервной-копии-и-восстановления) |
| Доставка мода | [Сквозное обновление](../CONTRIBUTING.md#сквозная-проверка-обновления) |
| Документация | [Строгая сборка сайта](../CONTRIBUTING.md#сайт-документации), затем `python tooling/docs/check_links.py` и `python tooling/docs/check_kit.py` |

Для полной проверки отдельной ветки в GitHub Actions выберите Build and test, нужную ветку и параметр full. Сверьте SHA запуска с проверяемым коммитом.
