param([string]$BaseUrl = 'http://localhost:18080')
$ErrorActionPreference = 'Stop'
$name = 'demo_' + [Guid]::NewGuid().ToString('N').Substring(0, 12)
$password = 'demo-password-123'
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("${name}:$password")) }
function Request([string]$Method, [string]$Path, $Body = $null, [bool]$Authenticated = $false) {
    $requestParams = @{ Method = $Method; Uri = "$BaseUrl$Path"; ContentType = 'application/json; charset=utf-8' }
    if ($Authenticated) { $requestParams.Headers = $headers }
    if ($null -ne $Body) { $requestParams.Body = [Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Depth 10)) }
    Invoke-RestMethod @requestParams
}
Request POST '/api/auth/register' @{username=$name; password=$password} | Out-Null
$article = Request POST '/api/contents' @{type='ARTICLE'; title='CMS demo article'; text='Java, PostgreSQL and Redis'; publishedAt='2026-01-01T10:00:00Z'} $true
$video = Request POST '/api/contents' @{type='VIDEO'; title='CMS demo video'; url='https://example.org/demo.mp4'; durationSeconds=120} $true
$podcast = Request POST '/api/contents' @{type='PODCAST'; title='CMS demo podcast'; url='https://example.org/feed.mp3'; episodes=@(@{title='Episode 1'; url='https://example.org/1.mp3'; durationSeconds=60})} $true
Write-Output "Created article=$($article.id), video=$($video.id), podcast=$($podcast.id)"
# Both reads exercise Redis caching. The integration tests also verify its TTL and invalidation.
Request GET "/api/contents/$($article.id)" | Out-Null
Request GET "/api/contents/$($article.id)" | Out-Null
1..3 | ForEach-Object { Request POST "/api/contents/$($article.id)/view" | Out-Null }
Request POST "/api/contents/$($video.id)/view" | Out-Null
Write-Output 'Top content over the last 60 minutes:'
Request GET '/api/analytics/top?limit=10' | ConvertTo-Json -Depth 10
Write-Output 'All-time article views:'
Request GET "/api/analytics/$($article.id)" | ConvertTo-Json
Request PUT "/api/contents/$($article.id)" @{type='ARTICLE'; title='Updated CMS demo article'; text='Updated text'} $true | Out-Null
$updated = Request GET "/api/contents/$($article.id)"
if ($updated.title -ne 'Updated CMS demo article') { throw 'Cache invalidation failed' }
Request DELETE "/api/contents/$($podcast.id)" $null $true | Out-Null
Write-Output "Demo passed. Article $($article.id) and video $($video.id) remain for inspection; podcast deleted."


