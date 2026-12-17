#requires -Version 7.2
param(
    [Parameter(Mandatory)][ValidateSet('Pause','Switch','Resume')][string] $Action,
    [ValidateSet('PROVIDER','MODEL')][string] $Scope
)
$ErrorActionPreference='Stop'
if ($Action -ne 'Pause' -and !$Scope) { throw 'Switch and Resume require -Scope PROVIDER or MODEL.' }
$compose=Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml'
$requested=([string]$Scope).ToUpperInvariant()
$operation=$Action.ToUpperInvariant()

# The exclusive control-row lock drains all new-work transactions. Receipt and
# delivery transactions do not need this row and may continue during the switch.
$result=@"
USE ai_creation_db;
START TRANSACTION;
SELECT dispatch_scope,paused,migration_version,scope_version INTO @source,@paused,@migration,@version
 FROM model_dispatch_control WHERE control_id=1 FOR UPDATE;
SET @switching=('$operation'='SWITCH' AND @paused AND @source<>'$requested');
SET @compatible=NOT EXISTS (
    SELECT 1 FROM task_attempt a JOIN creation_task t ON t.task_id=a.task_id
     WHERE t.status IN ('QUEUED','SUBMITTING','RUNNING','UNKNOWN','DELIVERING')
       AND ((t.model_id=302 AND a.provider_id<>402) OR (t.model_id<>302 AND a.provider_id<>401))
);
SET @to_model=(@switching AND '$requested'='MODEL');
SET @to_provider=(@switching AND '$requested'='PROVIDER' AND @compatible);

UPDATE model_dispatch_clock m JOIN creation_dispatch_clock c ON c.provider_id=401
 SET m.virtual_position=c.virtual_position,m.scan_position=NULL,m.scan_ready_at=NULL,m.scan_user_id=NULL
 WHERE @to_model AND m.model_id=301;
INSERT INTO model_dispatch_user(model_id,user_id,dispatch_weight,next_position)
SELECT src.model_id,src.user_id,src.dispatch_weight,src.next_position FROM (
    SELECT 301 model_id,user_id,dispatch_weight,next_position FROM creation_dispatch_user WHERE @to_model AND provider_id=401
) src
ON DUPLICATE KEY UPDATE dispatch_weight=src.dispatch_weight,next_position=src.next_position;
UPDATE creation_task SET dispatch_arrival=0
 WHERE @to_model AND @migration=0 AND model_id=302 AND status='QUEUED' AND dispatch_arrival<>0;
UPDATE model_dispatch_clock SET scan_position=NULL,scan_ready_at=NULL,scan_user_id=NULL
 WHERE @to_model AND model_id=302;

UPDATE creation_dispatch_clock c JOIN model_dispatch_clock m ON m.model_id=301
 SET c.virtual_position=m.virtual_position WHERE @to_provider AND c.provider_id=401;
INSERT INTO creation_dispatch_user(provider_id,user_id,dispatch_weight,next_position)
SELECT src.provider_id,src.user_id,src.dispatch_weight,src.next_position FROM (
    SELECT 401 provider_id,user_id,dispatch_weight,next_position FROM model_dispatch_user WHERE @to_provider AND model_id=301
) src
ON DUPLICATE KEY UPDATE dispatch_weight=src.dispatch_weight,next_position=src.next_position;

INSERT INTO model_dispatch_migration(scope_version,from_scope,to_scope,mapped_position)
SELECT @version+1,@source,'$requested',virtual_position FROM model_dispatch_clock
 WHERE model_id=301 AND (@to_model OR @to_provider);
UPDATE model_dispatch_control SET dispatch_scope='$requested',scope_version=scope_version+1,migration_version=1
 WHERE control_id=1 AND (@to_model OR @to_provider);
UPDATE model_dispatch_control SET paused=TRUE WHERE control_id=1 AND '$operation'='PAUSE';
UPDATE model_dispatch_control SET paused=FALSE
 WHERE control_id=1 AND '$operation'='RESUME' AND dispatch_scope='$requested';
SELECT IF('$operation'='PAUSE' OR
          ('$operation'='SWITCH' AND paused AND dispatch_scope='$requested') OR
          ('$operation'='RESUME' AND NOT paused AND dispatch_scope='$requested'),'OK','REFUSED'),
       dispatch_scope,paused,scope_version
 FROM model_dispatch_control WHERE control_id=1;
COMMIT;
"@ | docker compose -f $compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN'
if ($LASTEXITCODE -or $result -notmatch '^OK\s') {
    throw "Dispatch transition refused. Verify the work gate is paused before switching and the target scope matches before resuming. $result"
}
Write-Output $result
