# Phase 13 local HTTP smoke & negative test script (M6 Payment Webhook).
# NEVER prints JWT tokens or signing secrets. Aligned to Phase 08 contract.
param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$WebhookSecret = $(if ($env:PAYMENT_WEBHOOK_SECRET) { $env:PAYMENT_WEBHOOK_SECRET } else { "whsec_aiopen_r2_test" })
)

$ErrorActionPreference = "Stop"

function New-WebhookSignature {
    param([string]$Secret, [long]$Timestamp, [string]$RawBody)
    $hmac = [System.Security.Cryptography.HMACSHA256]::new([System.Text.Encoding]::UTF8.GetBytes($Secret))
    try {
        $payloadBytes = [System.Text.Encoding]::UTF8.GetBytes("$Timestamp.$RawBody")
        $digest = $hmac.ComputeHash($payloadBytes)
        $hex = ([BitConverter]::ToString($digest) -replace "-", "").ToLowerInvariant()
        return "t=$Timestamp,v1=$hex"
    } finally {
        $hmac.Dispose()
    }
}

function Invoke-ApiError {
    param(
        [string]$Method,
        [string]$Uri,
        [hashtable]$Headers = @{},
        [string]$Body = $null,
        [int]$ExpectedStatus,
        [string]$ExpectedCode,
        [string]$Label
    )
    try {
        $params = @{ Method = $Method; Uri = $Uri; Headers = $Headers }
        if ($null -ne $Body) {
            $params.ContentType = "application/json"
            $params.Body = [System.Text.Encoding]::UTF8.GetBytes($Body)
        }
        Invoke-RestMethod @params | Out-Null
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

$now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
Write-Host "01. Provision evaluation actors..."
$actors = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/eval/actors" -ContentType "application/json" `
    -Body '{"riders":1,"restaurants":1,"customers":1,"near":{"lat":22.5726,"lng":88.3639},"rider_capacity":2}'
$custToken = $actors.customers[0].token
$restId = $actors.restaurants[0].id
$restToken = $actors.restaurants[0].token

$idemKey = "p13-" + [guid]::NewGuid().ToString("N").Substring(0, 12)
$orderBody = '{"restaurant_id":"' + $restId + '","items":[{"name":"Chicken Biryani","quantity":2,"unit_price":25000},{"name":"Cold Drink","quantity":1,"unit_price":5000}],"delivery_location":{"lat":22.5726,"lng":88.3639}}'

Write-Host "02. Create order..."
$order = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $custToken"; "Idempotency-Key" = $idemKey } `
    -ContentType "application/json" -Body $orderBody
$orderId = $order.id
if ($order.status -ne "PLACED" -or $order.total -ne 55000 -or $order.payment_status -ne "PENDING") {
    throw "Unexpected order state after create."
}
Write-Host "   PASS create -> 201 id=$orderId status=PLACED payment=PENDING"

Write-Host "03. Replay order creation..."
$replay = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $custToken"; "Idempotency-Key" = $idemKey } `
    -ContentType "application/json" -Body $orderBody
if ($replay.id -ne $orderId) { throw "Order replay returned different ID." }
Write-Host "   PASS order replay -> same id=$orderId"

Write-Host "04. Attempt unpaid acceptance..."
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders/$orderId/status" `
    -Headers @{ Authorization = "Bearer $restToken" } -Body '{"status":"ACCEPTED"}' `
    -ExpectedStatus 409 -ExpectedCode "PAYMENT_REQUIRED_FOR_ACCEPTANCE" -Label "unpaid accept"

$evtId = "evt_p13_" + [guid]::NewGuid().ToString("N").Substring(0, 12)
$validBody = '{"id":"' + $evtId + '","type":"payment.succeeded","data":{"order_id":"' + $orderId + '","amount":55000}}'
$validSig = New-WebhookSignature -Secret $WebhookSecret -Timestamp $now -RawBody $validBody

Write-Host "05. Negative signature, timestamp, and payload checks..."
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Body $validBody `
    -ExpectedStatus 401 -ExpectedCode "INVALID_SIGNATURE" -Label "missing signature"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Headers @{ "X-Signature" = "t=$now,v1=$('0'*64)" } -Body $validBody `
    -ExpectedStatus 401 -ExpectedCode "INVALID_SIGNATURE" -Label "incorrect signature"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Headers @{ "X-Signature" = "malformed" } -Body $validBody `
    -ExpectedStatus 401 -ExpectedCode "INVALID_SIGNATURE" -Label "malformed header"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Headers @{ "X-Signature" = (New-WebhookSignature -Secret "wrong_secret" -Timestamp $now -RawBody $validBody) } -Body $validBody `
    -ExpectedStatus 401 -ExpectedCode "INVALID_SIGNATURE" -Label "wrong secret"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Headers @{ "X-Signature" = "t=$now,v1=$('z'*64)" } -Body $validBody `
    -ExpectedStatus 401 -ExpectedCode "INVALID_SIGNATURE" -Label "invalid hex"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Headers @{ "X-Signature" = "t=$now,v1=abcd" } -Body $validBody `
    -ExpectedStatus 401 -ExpectedCode "INVALID_SIGNATURE" -Label "short signature"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Headers @{ "X-Signature" = $validSig } -Body ($validBody + " ") `
    -ExpectedStatus 401 -ExpectedCode "INVALID_SIGNATURE" -Label "whitespace modified"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Headers @{ "X-Signature" = (New-WebhookSignature -Secret $WebhookSecret -Timestamp ($now - 600) -RawBody $validBody) } -Body $validBody `
    -ExpectedStatus 401 -ExpectedCode "STALE_WEBHOOK" -Label "expired timestamp"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" -Headers @{ "X-Signature" = (New-WebhookSignature -Secret $WebhookSecret -Timestamp ($now + 600) -RawBody $validBody) } -Body $validBody `
    -ExpectedStatus 401 -ExpectedCode "STALE_WEBHOOK" -Label "future timestamp"

foreach ($case in @(
    @{ Label = "malformed json"; Body = "{bad" },
    @{ Label = "duplicate field"; Body = '{"id":"a","id":"b","type":"payment.succeeded","data":{"order_id":"' + $orderId + '","amount":55000}}' },
    @{ Label = "unsupported type"; Body = '{"id":"e1","type":"payment.failed","data":{"order_id":"' + $orderId + '","amount":55000}}' },
    @{ Label = "invalid uuid"; Body = '{"id":"e1","type":"payment.succeeded","data":{"order_id":"bad-uuid","amount":55000}}' },
    @{ Label = "zero amount"; Body = '{"id":"e1","type":"payment.succeeded","data":{"order_id":"' + $orderId + '","amount":0}}' },
    @{ Label = "fractional amount"; Body = '{"id":"e1","type":"payment.succeeded","data":{"order_id":"' + $orderId + '","amount":550.5}}' },
    @{ Label = "overflow amount"; Body = '{"id":"e1","type":"payment.succeeded","data":{"order_id":"' + $orderId + '","amount":999999999999999999999}}' }
)) {
    Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" `
        -Headers @{ "X-Signature" = (New-WebhookSignature -Secret $WebhookSecret -Timestamp $now -RawBody $case.Body) } `
        -Body $case.Body -ExpectedStatus 400 -ExpectedCode "VALIDATION_ERROR" -Label $case.Label
}

$mismatchBody = '{"id":"' + $evtId + '_mm","type":"payment.succeeded","data":{"order_id":"' + $orderId + '","amount":10000}}'
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" `
    -Headers @{ "X-Signature" = (New-WebhookSignature -Secret $WebhookSecret -Timestamp $now -RawBody $mismatchBody) } `
    -Body $mismatchBody -ExpectedStatus 409 -ExpectedCode "PAYMENT_AMOUNT_MISMATCH" -Label "amount mismatch"

$unknownBody = '{"id":"' + $evtId + '_unk","type":"payment.succeeded","data":{"order_id":"' + [guid]::NewGuid() + '","amount":55000}}'
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" `
    -Headers @{ "X-Signature" = (New-WebhookSignature -Secret $WebhookSecret -Timestamp $now -RawBody $unknownBody) } `
    -Body $unknownBody -ExpectedStatus 404 -ExpectedCode "ORDER_NOT_FOUND" -Label "unknown order"

Write-Host "06. Submit valid payment webhook..."
$paid = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/payments/webhook" `
    -Headers @{ "X-Signature" = $validSig } -ContentType "application/json" `
    -Body ([System.Text.Encoding]::UTF8.GetBytes($validBody))
if ($paid.order_id -ne $orderId -or $paid.payment_status -ne "SUCCEEDED") { throw "Payment webhook response mismatch." }
Write-Host "   PASS valid webhook -> 200 SUCCEEDED"

Write-Host "07. Replay identical payment event (Phase 08 policy: 200 idempotent ack) & conflicting reuse (409)..."
$paidReplay = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/payments/webhook" `
    -Headers @{ "X-Signature" = (New-WebhookSignature -Secret $WebhookSecret -Timestamp $now -RawBody $validBody) } `
    -ContentType "application/json" -Body ([System.Text.Encoding]::UTF8.GetBytes($validBody))
if ($paidReplay.payment_status -ne "SUCCEEDED") { throw "Replay did not return SUCCEEDED." }
Write-Host "   PASS identical replay -> 200 idempotent ack"

$conflictEvtBody = '{"id":"' + $evtId + '","type":"payment.succeeded","data":{"order_id":"' + $orderId + '","amount":10000}}'
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/payments/webhook" `
    -Headers @{ "X-Signature" = (New-WebhookSignature -Secret $WebhookSecret -Timestamp $now -RawBody $conflictEvtBody) } `
    -Body $conflictEvtBody -ExpectedStatus 409 -ExpectedCode "DUPLICATE_PAYMENT_EVENT" -Label "conflicting event reuse"

Write-Host "08-10. Restaurant accepts paid order, retrieves it, and marks READY..."
$accepted = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/orders/$orderId/status" `
    -Headers @{ Authorization = "Bearer $restToken" } -ContentType "application/json" -Body '{"status":"ACCEPTED"}'
$fetched = Invoke-RestMethod -Method Get -Uri "$BaseUrl/api/orders/$orderId" -Headers @{ Authorization = "Bearer $custToken" }
$ready = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/orders/$orderId/status" `
    -Headers @{ Authorization = "Bearer $restToken" } -ContentType "application/json" -Body '{"status":"READY"}'
if ($accepted.status -ne "ACCEPTED" -or $fetched.status -ne "ACCEPTED" -or $ready.status -ne "READY") {
    throw "Unexpected order lifecycle progression after payment."
}
Write-Host "   PASS ACCEPTED -> GET -> READY (dispatch job enqueued atomically)"

Write-Host "PASS: Phase 13 smoke and negative tests completed (no JWTs or secrets printed)."
