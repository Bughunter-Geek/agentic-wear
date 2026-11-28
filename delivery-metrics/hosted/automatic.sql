SELECT COALESCE(SUM(CASE WHEN metric = 'watchSendAttempt' THEN n END), 0) AS started_on_watch,
       COALESCE(SUM(CASE WHEN metric = 'watchHostAccepted' THEN n END), 0) AS confirmed_by_host,
       COALESCE(SUM(CASE WHEN metric = 'watchReplyArrived' THEN n END), 0) AS fresh_replies_on_watch
FROM totals WHERE day BETWEEN date('now', '-29 days') AND date('now');
