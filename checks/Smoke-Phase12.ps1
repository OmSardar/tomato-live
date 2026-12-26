# Phase 12 local HTTP smoke test (Tests 1-10 + negative cases).
# NEVER prints full JWT tokens. Uses exact Phase 08 error codes.
param(
    [string]$BaseUrl = "http://127.0.0.1:8080",
    [string]$IdempotencyKey = ("order-p12-" + [guid]::NewGuid().ToString("N").Substring(0, 12))
)

$ErrorActionPreference = "Stop"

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
            $params.Body = $Body
        }
        Invoke-RestMethod @params | Out-Null
        throw "$Label failed: expected HTTP $ExpectedStatus ($ExpectedCode), but call succeeded."
    } catch {
        if ($null -eq $_.Exception.Response) { throw }
        $status = [int]$_.Exception.Response.StatusCode
        if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
            $raw = $_.ErrorDetails.Message
        } elseif ($_.Exception.Response.Content) {
            $raw = $_.Exception.Response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        } else {
            $reader = New-Object System.IO.StreamReader($_.Exception.Response.GetResponseStream())
            $raw = $reader.ReadToEnd()
            $reader.Close()
        }
        $err = $raw | ConvertFrom-Json
        if ($status -ne $ExpectedStatus -or $err.code -ne $ExpectedCode) {
            throw "$Label failed: expected $ExpectedStatus/$ExpectedCode, got $status/$($err.code)."
        }
        Write-Host "   PASS $Label -> $status $($err.code)"
    }
}

Write-Host "1. Test 1 - Generate evaluation actors (2 riders, 1 restaurant, 2 customers)..."
$actorBody = @{
    riders = 2
    restaurants = 1
    customers = 2
    near = @{ lat = 22.5726; lng = 88.3639 }
    rider_capacity = 2
} | ConvertTo-Json -Depth 4
$actors = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/eval/actors" -ContentType "application/json" -Body $actorBody
if ($actors.riders.Count -ne 2 -or $actors.restaurants.Count -ne 1 -or $actors.customers.Count -ne 2) {
    throw "Unexpected actor counts."
}
$c1Token = $actors.customers[0].token
$c2Token = $actors.customers[1].token
$restId = $actors.restaurants[0].id
$restToken = $actors.restaurants[0].token

$orderPayload = @{
    restaurant_id = $restId
    items = @(
        @{ name = "Chicken Biryani"; quantity = 2; unit_price = 25000 },
        @{ name = "Cold Drink"; quantity = 1; unit_price = 5000 }
    )
    delivery_location = @{ lat = 22.5726; lng = 88.3639 }
} | ConvertTo-Json -Depth 5

Write-Host "2. Test 2 - Create order (key=$IdempotencyKey)..."
$createResp = Invoke-WebRequest -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $c1Token"; "Idempotency-Key" = $IdempotencyKey } `
    -ContentType "application/json" -Body $orderPayload
$created = $createResp.Content | ConvertFrom-Json
if ([int]$createResp.StatusCode -ne 201 -or $created.status -ne "PLACED" -or $created.total -ne 55000 -or $created.payment_status -ne "PENDING" -or $null -ne $created.rider_id) {
    throw "Test 2 failed: unexpected creation response."
}
$orderId = $created.id
Write-Host "   PASS create -> 201 id=$orderId total=$($created.total) status=$($created.status)"

Write-Host "3. Test 3 - Identical replay..."
$replayResp = Invoke-WebRequest -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $c1Token"; "Idempotency-Key" = $IdempotencyKey } `
    -ContentType "application/json" -Body $orderPayload
$replayed = $replayResp.Content | ConvertFrom-Json
if ([int]$replayResp.StatusCode -ne 201 -or $replayed.id -ne $orderId -or $replayed.status -ne "PLACED" -or $replayed.total -ne 55000) {
    throw "Test 3 failed: replay did not return original response."
}
Write-Host "   PASS identical replay -> 201 same id=$orderId"

Write-Host "4. Test 4 - Conflicting replay (quantity changed 2 -> 3)..."
$conflictPayload = @{
    restaurant_id = $restId
    items = @(
        @{ name = "Chicken Biryani"; quantity = 3; unit_price = 25000 },
        @{ name = "Cold Drink"; quantity = 1; unit_price = 5000 }
    )
    delivery_location = @{ lat = 22.5726; lng = 88.3639 }
} | ConvertTo-Json -Depth 5
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $c1Token"; "Idempotency-Key" = $IdempotencyKey } `
    -Body $conflictPayload -ExpectedStatus 409 -ExpectedCode "IDEMPOTENCY_CONFLICT" -Label "conflicting replay"

Write-Host "5. Test 5 - Retrieve order as owning customer..."
$fetched = Invoke-RestMethod -Method Get -Uri "$BaseUrl/api/orders/$orderId" -Headers @{ Authorization = "Bearer $c1Token" }
if ($fetched.id -ne $orderId -or $fetched.status -ne "PLACED") {
    throw "Test 5 failed: unexpected GET response."
}
Write-Host "   PASS owner GET -> 200 status=$($fetched.status)"

Write-Host "6. Test 6 - Unauthorized retrieval as second customer..."
Invoke-ApiError -Method Get -Uri "$BaseUrl/api/orders/$orderId" `
    -Headers @{ Authorization = "Bearer $c2Token" } `
    -ExpectedStatus 403 -ExpectedCode "ACCESS_DENIED" -Label "cross-customer GET"

Write-Host "7. Test 7 - Accept unpaid order as owning restaurant..."
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders/$orderId/status" `
    -Headers @{ Authorization = "Bearer $restToken" } `
    -Body '{"status":"ACCEPTED"}' -ExpectedStatus 409 -ExpectedCode "PAYMENT_REQUIRED_FOR_ACCEPTANCE" -Label "accept unpaid"

Write-Host "8. Test 8 - Illegal transition PLACED -> READY..."
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders/$orderId/status" `
    -Headers @{ Authorization = "Bearer $restToken" } `
    -Body '{"status":"READY"}' -ExpectedStatus 409 -ExpectedCode "INVALID_ORDER_TRANSITION" -Label "PLACED -> READY"

Write-Host "9. Test 9 - Cancel PLACED order as owning customer..."
$cancelled = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/orders/$orderId/status" `
    -Headers @{ Authorization = "Bearer $c1Token" } `
    -ContentType "application/json" -Body '{"status":"CANCELLED"}'
if ($cancelled.status -ne "CANCELLED") {
    throw "Test 9 failed: expected CANCELLED, got $($cancelled.status)."
}
Write-Host "   PASS owner cancel -> 200 status=CANCELLED"

Write-Host "10. Test 10 - Replay original POST after cancellation vs GET..."
$postAfterCancel = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $c1Token"; "Idempotency-Key" = $IdempotencyKey } `
    -ContentType "application/json" -Body $orderPayload
$getAfterCancel = Invoke-RestMethod -Method Get -Uri "$BaseUrl/api/orders/$orderId" `
    -Headers @{ Authorization = "Bearer $c1Token" }
if ($postAfterCancel.status -ne "PLACED" -or $getAfterCancel.status -ne "CANCELLED") {
    throw "Test 10 failed: POST replay=$($postAfterCancel.status) GET=$($getAfterCancel.status)."
}
Write-Host "   PASS POST replay=PLACED, GET=CANCELLED"

Write-Host "11. Negative checks (missing JWT, restaurant creating order, missing key, zero total, fractional qty)..."
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders" -Body $orderPayload `
    -ExpectedStatus 401 -ExpectedCode "INVALID_TOKEN" -Label "missing JWT"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $restToken"; "Idempotency-Key" = "neg-role" } `
    -Body $orderPayload -ExpectedStatus 403 -ExpectedCode "ACCESS_DENIED" -Label "restaurant creates order"
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $c1Token" } `
    -Body $orderPayload -ExpectedStatus 400 -ExpectedCode "IDEMPOTENCY_KEY_REQUIRED" -Label "missing Idempotency-Key"
$zeroPayload = (@{
    restaurant_id = $restId
    items = @(@{ name = "Free"; quantity = 1; unit_price = 0 })
    delivery_location = @{ lat = 22.5726; lng = 88.3639 }
} | ConvertTo-Json -Depth 5)
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $c1Token"; "Idempotency-Key" = ("neg-zero-" + [guid]::NewGuid().ToString("N")) } `
    -Body $zeroPayload -ExpectedStatus 400 -ExpectedCode "VALIDATION_ERROR" -Label "zero total"
$fracPayload = '{"restaurant_id":"' + $restId + '","items":[{"name":"Biryani","quantity":1.5,"unit_price":25000}],"delivery_location":{"lat":22.5726,"lng":88.3639}}'
Invoke-ApiError -Method Post -Uri "$BaseUrl/api/orders" `
    -Headers @{ Authorization = "Bearer $c1Token"; "Idempotency-Key" = ("neg-frac-" + [guid]::NewGuid().ToString("N")) } `
    -Body $fracPayload -ExpectedStatus 400 -ExpectedCode "VALIDATION_ERROR" -Label "fractional quantity"

Write-Host "PASS: Phase 12 smoke tests completed (no JWTs printed)."
