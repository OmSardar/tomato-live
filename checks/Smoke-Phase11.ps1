# Phase 11 local HTTP smoke test (does NOT print full JWT tokens).
param(
    [string]$BaseUrl = "http://127.0.0.1:8080"
)

$ErrorActionPreference = "Stop"

Write-Host "1. Provisioning evaluation actors (2 riders, 1 restaurant, 2 customers)..."
$body = @{
    riders = 2
    restaurants = 1
    customers = 2
    near = @{ lat = 22.5726; lng = 88.3639 }
    rider_capacity = 2
} | ConvertTo-Json -Depth 4

$actors = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/eval/actors" -ContentType "application/json" -Body $body
if ($actors.riders.Count -ne 2 -or $actors.restaurants.Count -ne 1 -or $actors.customers.Count -ne 2) {
    throw "Unexpected actor counts returned."
}

Write-Host "2. Verifying /api/me for customer, restaurant, and rider..."
foreach ($pair in @(
    @{ Role = "CUSTOMER";   Token = $actors.customers[0].token;   Id = $actors.customers[0].id },
    @{ Role = "RESTAURANT"; Token = $actors.restaurants[0].token; Id = $actors.restaurants[0].id },
    @{ Role = "RIDER";      Token = $actors.riders[0].token;      Id = $actors.riders[0].id }
)) {
    $me = Invoke-RestMethod -Method Get -Uri "$BaseUrl/api/me" -Headers @{ Authorization = "Bearer $($pair.Token)" }
    if ($me.role -ne $pair.Role -or $me.actor_id -ne $pair.Id) {
        throw "Identity mismatch for role $($pair.Role)."
    }
    Write-Host "   PASS /api/me role=$($me.role) actor_id=$($me.actor_id)"
}

Write-Host "3. Verifying unauthorized access rejection (missing JWT -> 401, customer -> /api/admin/me -> 403)..."
try {
    Invoke-RestMethod -Method Get -Uri "$BaseUrl/api/me" | Out-Null
    throw "Expected 401 for missing JWT"
} catch {
    if ($_.Exception.Response.StatusCode.value__ -ne 401) { throw }
    Write-Host "   PASS missing JWT -> 401"
}

try {
    Invoke-RestMethod -Method Get -Uri "$BaseUrl/api/admin/me" -Headers @{ Authorization = "Bearer $($actors.customers[0].token)" } | Out-Null
    throw "Expected 403 for customer accessing /api/admin/me"
} catch {
    if ($_.Exception.Response.StatusCode.value__ -ne 403) { throw }
    Write-Host "   PASS customer -> /api/admin/me -> 403"
}

Write-Host "PASS: Phase 11 smoke check completed (no JWTs printed)."
