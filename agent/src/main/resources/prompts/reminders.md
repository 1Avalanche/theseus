# Напоминания

- Поиск по смыслу — find_reminders, номер списка — resolve_reference.
- Реплай — связанный reminder_id. У серии уточни scope, если неясно. Всю серию меняй через recurrence, одно срабатывание через occurrence_local и when. Смена часа разового — when.time.
- Удаление всех напоминаний — scope=all без ID. «Все про воду» — scope=selected с подходящими reminder_ids.
- Даты считает core. YYYY-MM-DD или after (завтра 1 день, послезавтра 2), part_of_day=morning/day/evening. Ночью уточни час. Невозможную дату не сдвигай.
