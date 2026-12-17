USE ai_creation_db;

-- Migrate while old Creation workers are stopped. Existing counters already include
-- both historical and new attempts, so repeated runs only initialize missing rows.
INSERT INTO budget_daily(scope_type,scope_id,biz_day,limit_value,reserved_value,used_value)
SELECT scope.kind, CASE scope.kind
                       WHEN 'PLATFORM' THEN 0 WHEN 'PROVIDER' THEN l.provider_id ELSE t.user_id END,
       l.budget_day, IF(scope.kind='USER',2,280000),
       SUM(CASE WHEN l.actual_cost IS NULL
           THEN IF(scope.kind='USER',1,l.estimated_cost) ELSE 0 END),
       SUM(CASE WHEN l.actual_cost IS NOT NULL AND l.status<>'NOT_SENT'
           THEN IF(scope.kind='USER',1,l.actual_cost) ELSE 0 END)
  FROM model_cost_ledger l
  JOIN task_attempt a ON a.attempt_id=l.attempt_id AND a.provider_id=l.provider_id
  JOIN creation_task t ON t.task_id=a.task_id
  CROSS JOIN (SELECT 'PLATFORM' AS kind UNION ALL SELECT 'PROVIDER' UNION ALL SELECT 'USER') scope
 WHERE l.provider_id=402
 GROUP BY scope.kind, CASE scope.kind
                          WHEN 'PLATFORM' THEN 0 WHEN 'PROVIDER' THEN l.provider_id ELSE t.user_id END, l.budget_day
ON DUPLICATE KEY UPDATE limit_value=budget_daily.limit_value;
