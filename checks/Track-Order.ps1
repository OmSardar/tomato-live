# Unbuffered SSE live order tracking client (Phase 16 / M5).
# Reads customer JWT exclusively from $env:TOMATO_CUSTOMER_TOKEN (never hardcoded or printed).
param(
    [Parameter(Mandatory = $true)]
    [string]$OrderId,
    [string]$BaseUrl = "http://localhost:8080"
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($env:TOMATO_CUSTOMER_TOKEN)) {
    throw "Set `$env:TOMATO_CUSTOMER_TOKEN to the owning customer's Bearer JWT before running Track-Order.ps1."
}

$parsed = [guid]::Empty
if (-not [guid]::TryParse($OrderId, [ref]$parsed)) {
    throw "OrderId must be a valid UUID."
}

$uri = "$($BaseUrl.TrimEnd('/'))/api/orders/$OrderId/track"
Write-Host "Connecting to SSE stream: $uri (press Ctrl+C to disconnect)"
curl.exe -N `
    -H "Accept: text/event-stream" `
    -H "Authorization: Bearer $env:TOMATO_CUSTOMER_TOKEN" `
    "$uri"
