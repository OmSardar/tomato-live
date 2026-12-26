# Phase 14 HTTP smoke & authorization check (M3 Rider Location).
# NEVER prints JWT tokens.
param(
    [string]$BaseUrl = "http://127.0.0.1:8080"
)

$ErrorActionPreference = "Stop"

function Invoke-ApiError {
    param(
        [string]$Uri,
        [hashtable]$Headers = @{},
        [string]$Body,
        [int]$ExpectedStatus,
        [string]$ExpectedCode,
        [string]$Label
    )
    try {
        Invoke-RestMethod -Method Post -Uri $Uri -Headers $Headers -ContentType "application/json" -Body $Body | Out-Null
        throw "$Label failed: expected $ExpectedStatus/$ExpectedCode, got 2xx."
    } catch {
        if ($null -eq $_.Exception.Response) { throw }
        $status = [int]$_.Exception.Response.StatusCode
        if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
            $raw = $_.ErrorDetails.Message
        } elseif ($_.Exception.Response.Content) {
            $raw = $_.Exception.Response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        } else {
            throw
        }
        $err = $raw | ConvertFrom-Json
        if ($status -ne $ExpectedStatus -or $err.code -ne $ExpectedCode) {
            throw "$Label failed: expected $ExpectedStatus/$ExpectedCode, got $status/$($err.code)."
        }
        Write-Host "   PASS $Label -> $status $($err.code)"
    }
}

Write-Host "01. Provision eval actors (2R/1Rest/2C)..."
$actors = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/eval/actors" -ContentType "application/json" `
    -Body '{"riders":2,"restaurants":1,"customers":2,"near":{"lat":22.5726,"lng":88.3639},"rider_capacity":2}'
$r1Id = $actors.riders[0].id
$r1Token = $actors.riders[0].token
$r2Id = $actors.riders[1].id
$restToken = $actors.restaurants[0].token
$custToken = $actors.customers[0].token

Write-Host "02-03. Valid self location updates (initial + overwrite)..."
$p1 = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/riders/$r1Id/location" `
    -Headers @{ Authorization = "Bearer $r1Token" } -ContentType "application/json" -Body '{"lat":22.5726,"lng":88.3639}'
$p2 = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/riders/$r1Id/location" `
    -Headers @{ Authorization = "Bearer $r1Token" } -ContentType "application/json" -Body '{"lat":22.5735,"lng":88.3645}'
if (-not $p1.updated_at -or -not $p2.updated_at) { throw "Missing updated_at." }
Write-Host "   PASS valid update x2 updated_at=$($p2.updated_at)"

Write-Host "04-10. Negative authorization & validation checks..."
Invoke-ApiError -Uri "$BaseUrl/api/riders/$r2Id/location" -Headers @{ Authorization = "Bearer $r1Token" } `
    -Body '{"lat":22.5726,"lng":88.3639}' -ExpectedStatus 403 -ExpectedCode "ACCESS_DENIED" -Label "wrong rider"
Invoke-ApiError -Uri "$BaseUrl/api/riders/$r1Id/location" -Headers @{ Authorization = "Bearer $custToken" } `
    -Body '{"lat":22.5726,"lng":88.3639}' -ExpectedStatus 403 -ExpectedCode "ACCESS_DENIED" -Label "customer role"
Invoke-ApiError -Uri "$BaseUrl/api/riders/$r1Id/location" -Headers @{ Authorization = "Bearer $restToken" } `
    -Body '{"lat":22.5726,"lng":88.3639}' -ExpectedStatus 403 -ExpectedCode "ACCESS_DENIED" -Label "restaurant role"
Invoke-ApiError -Uri "$BaseUrl/api/riders/$r1Id/location" -Headers @{ Authorization = "Bearer $r1Token" } `
    -Body '{"lat":89.0,"lng":88.3639}' -ExpectedStatus 400 -ExpectedCode "INVALID_COORDINATES" -Label "invalid latitude"
Invoke-ApiError -Uri "$BaseUrl/api/riders/$r1Id/location" -Headers @{ Authorization = "Bearer $r1Token" } `
    -Body '{"lat":22.5726}' -ExpectedStatus 400 -ExpectedCode "INVALID_COORDINATES" -Label "missing longitude"
Invoke-ApiError -Uri "$BaseUrl/api/riders/$r1Id/location" `
    -Body '{"lat":22.5726,"lng":88.3639}' -ExpectedStatus 401 -ExpectedCode "INVALID_TOKEN" -Label "missing JWT"
Invoke-ApiError -Uri "$BaseUrl/api/riders/not-a-uuid/location" -Headers @{ Authorization = "Bearer $r1Token" } `
    -Body '{"lat":22.5726,"lng":88.3639}' -ExpectedStatus 400 -ExpectedCode "VALIDATION_ERROR" -Label "invalid rider UUID"

Write-Host "PASS: Phase 14 smoke checks completed (no JWTs printed)."
