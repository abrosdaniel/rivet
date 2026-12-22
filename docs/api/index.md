# Создавать с Rivet

Rivet предоставляет данные и операции сервера сторонним модам и приложениям. Выберите способ подключения.

## Начните с результата

| Задача | Пример | Что потребуется |
| --- | --- | --- |
| Онлайн на сайте | [Первый виджет](quickstart.md) | HTTP и право `server.status.read` |
| Обновления без опроса | [Подписки](websocket.md) | Отдельный WebSocket и права подписки |
| Игровой ивент | [Проект Studio](../server/studio.md) | Доступ автора к редактору |
| Условие показа из другого мода | [Сигнал Studio](studio-signal.md) | Мод на сервере и Java API |
| Метки своего мода | [Слой карты](java-map-layers.md) | Java API и явно заданная аудитория |
| Разработка с ИИ | [Примеры и справочник](../agents/index.md) | Задача и версия установленного Rivet |

Скачайте [OpenAPI](openapi.json) для генерации типов. Перед вызовом проверьте возможности своего сервера. Старые операции событий сообщества в схеме не управляют Studio.

## Выберите API

<div class="rivet-topic-grid" markdown>

<div class="rivet-topic-card" markdown>

[REST](rest.md)

Для backend сайта или доверенного приложения.

</div>

<div class="rivet-topic-card" markdown>

[WebSocket](websocket.md)

Получайте изменения в реальном времени.

</div>

<div class="rivet-topic-card" markdown>

[Java](java.md)

Для мода, работающего в той же JVM.

</div>

<div class="rivet-topic-card" markdown>

[Карта](rest-terrain.md)

Тайлы поверхности, изометрии и пещер.

</div>

</div>

## Перед подключением

<div class="rivet-topic-grid" markdown>

<div class="rivet-topic-card" markdown>

[Настройка сервера](../server/api.md)

Владелец включает API и выдаёт ключ через консоль.

</div>

<div class="rivet-topic-card" markdown>

[Авторизация](rest-auth.md)

Права приложения и сессия игрока.

</div>

<div class="rivet-topic-card" markdown>

[Запросы и ошибки](rest-requests.md)

Общий формат, курсоры и повтор операций.

</div>

<div class="rivet-topic-card" markdown>

[Браузерный доступ](rest-tickets.md)

Одноразовый ticket вместо ключа в браузере.

</div>

</div>
