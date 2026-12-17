#requires -Version 7.2
param(
    [Parameter(Mandatory)][ValidateRange(1,[long]::MaxValue)][long] $ActorId,
    [Parameter(Mandatory)][ValidateRange(1,[long]::MaxValue)][long] $UserId,
    [Parameter(Mandatory)][ValidateSet('VIEWER','REVIEWER','OPERATOR','FINANCE','AUDITOR')][string] $Role,
    [Parameter(Mandatory)][ValidateSet('GRANT','REVOKE')][string] $Action,
    [Parameter(Mandatory)][string] $Reason,
    [DateTimeOffset] $ExpiresAt
)
$ErrorActionPreference = 'Stop'
$compose = Join-Path $PSScriptRoot '../../deploy/ai/compose.yaml'
$Reason = $Reason.Trim()
if ($Reason.Length -lt 2 -or $Reason.Length -gt 200) {
    throw 'Reason must contain 2 to 200 characters.'
}
$roleName = $Role.ToUpperInvariant()
$grant = $Action -eq 'GRANT'
$expiry = 'NULL'
if ($PSBoundParameters.ContainsKey('ExpiresAt')) {
    if (!$grant -or $ExpiresAt -le [DateTimeOffset]::UtcNow -or $ExpiresAt.UtcDateTime.Year -gt 9998) {
        throw 'An expiry must be in the future and can only be set when granting a role.'
    }
    $expiry = "'" + $ExpiresAt.UtcDateTime.ToString('yyyy-MM-dd HH:mm:ss.fff', [Globalization.CultureInfo]::InvariantCulture) + "'"
}
$trace = [guid]::NewGuid().ToString()
$reasonHex = [Convert]::ToHexString([Text.Encoding]::UTF8.GetBytes($Reason))
$auditAction = if ($grant) { 'ROLE_GRANT' } else { 'ROLE_REVOKE' }
$change = if ($grant) { "expires_at=$expiry,revoked_at=NULL" } else { "revoked_at=COALESCE(revoked_at,UTC_TIMESTAMP(3))" }

# Serialize role changes on their primary key. A new row starts revoked until the grant is committed.
$result = @"
USE ai_creation_db;
START TRANSACTION;
SET @now=UTC_TIMESTAMP(3);
INSERT INTO ops_role(user_id,role,revoked_at) VALUES ($UserId,'$roleName',@now)
ON DUPLICATE KEY UPDATE user_id=ops_role.user_id;
SET @created=ROW_COUNT();
SELECT IF(@created=1,NULL,JSON_OBJECT('role',role,'expiresAt',expires_at,'revokedAt',revoked_at))
  INTO @before_role FROM ops_role WHERE user_id=$UserId AND role='$roleName' FOR UPDATE;
UPDATE ops_role SET $change WHERE user_id=$UserId AND role='$roleName';
INSERT INTO ops_audit(actor_id,action,target,reason,before_json,after_json,trace_id,result)
SELECT $ActorId,'$auditAction','USER:$($UserId):$roleName',CONVERT(UNHEX('$reasonHex') USING utf8mb4),@before_role,
       JSON_OBJECT('role',role,'expiresAt',expires_at,'revokedAt',revoked_at),'$trace','SUCCESS'
  FROM ops_role WHERE user_id=$UserId AND role='$roleName';
COMMIT;
SELECT LAST_INSERT_ID();
"@ | docker compose -f $compose exec -T mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD mysql -uroot -BN --default-character-set=utf8mb4'
if ($LASTEXITCODE -or $result -notmatch '^[1-9][0-9]*$') { throw "Role change failed. Trace $trace" }
Write-Output "Recorded role change $result with trace $trace"
