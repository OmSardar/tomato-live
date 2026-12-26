param(
    [Parameter(Mandatory = $true)]
    [string]$OrderId,
    [string]$BaseUrl = "http://localhost:8080",
    [switch]$RequireGemini
)

$ErrorActionPreference = "Stop"

$token = $env:TOMATO_CUSTOMER_TOKEN
if ([string]::IsNullOrWhiteSpace($token)) {
    Write-Error "Set TOMATO_CUSTOMER_TOKEN environment variable before running Check-Support.ps1."
    exit 1
}

$parsedOrderId = [guid]::Empty
if (-not [guid]::TryParse($OrderId, [ref]$parsedOrderId)) {
    Write-Error "OrderId must be a valid UUID."
    exit 1
}

$base = $BaseUrl.TrimEnd('/')
$headers = @{
    Authorization = "Bearer $token"
    Accept        = "application/json"
}

$orderResp = Invoke-RestMethod -Method Get -Uri "$base/api/orders/$OrderId" -Headers $headers
$expectedStatus = [string]$orderResp.status

$validDelayReasons = @(
    "PAYMENT_PENDING",
    "RESTAURANT_PREPARATION",
    "NO_AVAILABLE_RIDER",
    "RIDER_ACCEPTANCE_TIMEOUT",
    "RIDER_OFFLINE",
    "DELIVERY_DELAY",
    "UNKNOWN"
)

$checks = @(
    @{ Question = "Where is my order?"; ExpectedTool = "get_order_progress" },
    @{ Question = "Why is my order late?"; ExpectedTool = "diagnose_delay" }
)

foreach ($check in $checks) {
    $body = @{
        order_id = $OrderId
        question = $check.Question
    } | ConvertTo-Json -Compress

    $webResp = Invoke-WebRequest -Method Post `
        -Uri "$base/api/support/ask" `
        -Headers $headers `
        -ContentType "application/json" `
        -Body $body `
        -UseBasicParsing

    $router = [string]($webResp.Headers["X-Support-Router"] | Select-Object -First 1)
    $tool = [string]($webResp.Headers["X-Support-Tool"] | Select-Object -First 1)
    $json = $webResp.Content | ConvertFrom-Json

    if ($null -eq $json.order_id -or $null -eq $json.status -or $null -eq $json.answer -or $null -eq $json.delay_reason) {
        Write-Error "Support response missing required fields (order_id, status, answer, delay_reason)."
        exit 1
    }
    if ([string]$json.status -ne $expectedStatus) {
        Write-Error "Status mismatch: order API returned '$expectedStatus' but support returned '$($json.status)'."
        exit 1
    }
    if ($validDelayReasons -notcontains [string]$json.delay_reason) {
        Write-Error "Invalid delay_reason returned: '$($json.delay_reason)'."
        exit 1
    }
    if ($router -ne "gemini" -and $router -ne "local") {
        Write-Error "Unexpected X-Support-Router header: '$router'."
        exit 1
    }
    if ($tool -ne $check.ExpectedTool) {
        Write-Error "Expected tool '$($check.ExpectedTool)' for '$($check.Question)' but received '$tool'."
        exit 1
    }
    if ($RequireGemini -and $router -ne "gemini") {
        Write-Error "RequireGemini enabled, but response used router '$router' instead of 'gemini'."
        exit 1
    }

    Write-Output "$router / $tool / $($json.status) / $($json.delay_reason)"
}
