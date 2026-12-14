param([string]$BaseUrl='http://127.0.0.1:18080', [ValidateSet('PUT','DELETE')][string]$FirstMutation='PUT', [ValidateSet('pause','stop')][string]$FailureMode='pause')
$ErrorActionPreference='Stop'
$user='fault_'+[Guid]::NewGuid().ToString('N').Substring(0,12)
$auth='Basic '+[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("${user}:example-password-123"))
function Send([string]$Method,[string]$Path,$Body=$null,[int]$Expected=200) {
  $p=@{Uri="$BaseUrl$Path";Method=$Method;Headers=@{Authorization=$auth};SkipHttpErrorCheck=$true;TimeoutSec=8}
  if($Path -eq '/api/auth/register'){$p.Headers=@{}}
  if($null -ne $Body){$p.ContentType='application/json';$p.Body=($Body|ConvertTo-Json -Depth 8)}
  $sw=[Diagnostics.Stopwatch]::StartNew();$r=Invoke-WebRequest @p;$sw.Stop()
  if([int]$r.StatusCode -ne $Expected){throw "$Method $Path expected $Expected got $($r.StatusCode): $($r.Content)"}
  Write-Host "$Method $Path => $Expected in $($sw.ElapsedMilliseconds)ms"
  if($sw.ElapsedMilliseconds -gt 2500){throw "Request exceeded 2500ms fault-test budget"}
  if($r.Content){
    $payload=if($r.Content -is [byte[]]){[Text.Encoding]::UTF8.GetString($r.Content)}else{[string]$r.Content}
    return ($payload|ConvertFrom-Json)
  }
}
Send POST '/api/auth/register' @{username=$user;password='example-password-123'} 201 | Out-Null
$a=Send POST '/api/contents' @{type='ARTICLE';title='Before outage';text='Database source of truth'} 201
$b=Send POST '/api/contents' @{type='ARTICLE';title='Delete during outage';text='Delete test'} 201
Send GET "/api/contents/$($a.id)" | Out-Null
Send GET "/api/contents/$($b.id)" | Out-Null
try {
  docker compose -p vanya-cms $FailureMode redis
  if($LASTEXITCODE){throw 'Cannot pause test Redis'}
  if($FirstMutation -eq 'DELETE'){Send DELETE "/api/contents/$($b.id)" $null 204 | Out-Null}
  Send PUT "/api/contents/$($a.id)" @{type='ARTICLE';title='After outage';text='Committed update'} | Out-Null
  Send GET "/api/contents/$($a.id)" | Out-Null
  if($FirstMutation -eq 'PUT'){Send DELETE "/api/contents/$($b.id)" $null 204 | Out-Null}
  Send DELETE "/api/contents/$($b.id)" $null 404 | Out-Null
  Send POST "/api/contents/$($a.id)/view" $null 503 | Out-Null
} finally {
  if($FailureMode -eq 'pause'){docker compose -p vanya-cms unpause redis}
  else {docker compose -p vanya-cms start redis}
}
$r=Send GET "/api/contents/$($a.id)"
if($r.title -ne 'After outage'){throw 'Stale cache after recovery'}
Send GET "/api/contents/$($b.id)" $null 404 | Out-Null
Send GET '/actuator/metrics/cms.cache.errors' | ConvertTo-Json -Depth 8 | Write-Host
Write-Host 'PASS: suspended Redis, SQL fallback, committed writes, repeat DELETE, recovery quarantine.'
