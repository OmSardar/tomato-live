# Single-rider local movement simulator (Phase 14 development utility).
# NEVER prints full JWT tokens. Does NOT trigger external navigation or payments.
param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [int]$Pings = 12,
    [int]$IntervalSeconds = 5,
    [double]$StartLat = 22.5726,
    [double]$StartLng = 88.3639,
    [double]$LatStep = 0.0002
)

$ErrorActionPreference = "Stop"

if ($Pings -lt 1 -or $IntervalSeconds -lt 1) {
    throw "Pings and IntervalSeconds must be positive integers."
}

Write-Host "Generating single evaluation rider near ($StartLat, $StartLng)..."
$actorBody = @{
    riders = 1
    restaurants = 0
    customers = 0
    near = @{ lat = $StartLat; lng = $StartLng }
    rider_capacity = 2
} | ConvertTo-Json -Depth 4

$actors = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/eval/actors" -ContentType "application/json" -Body $actorBody
if ($actors.riders.Count -ne 1) {
    throw "Expected 1 rider from /api/eval/actors."
}

$riderId = $actors.riders[0].id
$riderToken = $actors.riders[0].token
Write-Host "Simulating rider_id=$riderId for $Pings pings every ${IntervalSeconds}s (JWT suppressed)..."

for ($i = 0; $i -lt $Pings; $i++) {
    $lat = [Math]::Round($StartLat + ($i * $LatStep), 6)
    $lng = [Math]::Round($StartLng, 6)
    if ($lat -gt 85.05112878 -or $lat -lt -85.05112878 -or $lng -gt 180.0 -or $lng -lt -180.0) {
        throw "Simulated coordinates ($lat, $lng) left Redis GEO bounds."
    }

    $body = (@{ lat = $lat; lng = $lng } | ConvertTo-Json -Compress)
    try {
        $resp = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/riders/$riderId/location" `
            -Headers @{ Authorization = "Bearer $riderToken" } `
            -ContentType "application/json" -Body $body
        Write-Host ("Ping {0,2}/{1}: lat={2} lng={3} updated_at={4}" -f ($i + 1), $Pings, $lat, $lng, $resp.updated_at)
    } catch {
        Write-Error ("Ping {0}/{1} failed: {2}" -f ($i + 1), $Pings, $_.Exception.Message)
        throw
    }

    if ($i -lt ($Pings - 1)) {
        Start-Sleep -Seconds $IntervalSeconds
    }
}

Write-Host "Simulation completed for rider_id=$riderId."
