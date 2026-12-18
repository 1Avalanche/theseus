-- Старый агент записывает результат complete, но ещё не знает о списках V6.
-- Используем ID из пути: user_id у административной операции может быть NULL.
CREATE FUNCTION erase_completed_user_reply_lists() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM agent.reminder_reply_lists
    WHERE user_id = split_part(NEW.path, '/', 3)::bigint;
    RETURN NEW;
END;
$$;

CREATE TRIGGER erase_completed_user_reply_lists
AFTER INSERT OR UPDATE OF response_status ON outgoing_operations
FOR EACH ROW
WHEN (NEW.method = 'POST' AND NEW.response_status BETWEEN 200 AND 299
      AND NEW.path ~ '^/users/[1-9][0-9]*/hard-delete/complete$')
EXECUTE FUNCTION erase_completed_user_reply_lists();

-- Удаления, завершённые при откате с V6 до установки этого триггера.
DELETE FROM reminder_reply_lists AS lists
USING outgoing_operations AS op
WHERE op.method = 'POST' AND op.response_status BETWEEN 200 AND 299
  AND op.path = '/users/' || lists.user_id || '/hard-delete/complete';
