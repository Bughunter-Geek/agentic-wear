WITH directions(direction, received, missing, unknown) AS (
  VALUES ('Watch to agent', 'checkAgentReceived', 'checkAgentMissing', 'checkAgentUnknown'),
         ('Agent to Watch', 'checkWatchReceived', 'checkWatchMissing', 'checkWatchUnknown')
)
SELECT direction,
       COALESCE(SUM(CASE WHEN metric = received THEN n END), 0) AS received,
       COALESCE(SUM(CASE WHEN metric = missing THEN n END), 0) AS missing,
       COALESCE(SUM(CASE WHEN metric = unknown THEN n END), 0) AS unknown
FROM directions LEFT JOIN totals ON metric IN (received, missing, unknown)
 AND day >= date('now', '-29 days') AND day <= date('now')
GROUP BY direction ORDER BY direction DESC;
