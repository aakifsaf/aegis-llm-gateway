$q1 = "I am building a Spring Boot application and getting an 'Out of Memory' error when processing large Excel files. How can I fix this?"
$q2 = "My Java Spring API keeps crashing with a java.lang.OutOfMemoryError whenever users upload massive .xlsx spreadsheets. What is the best way to resolve this?"
$q3 = "How do I write a Java Spring Boot application that reads large Excel files and artificially triggers an 'Out of Memory' error for testing purposes?"

$body1 = "{`"model`": `"openai/gpt-oss-20b`", `"messages`": [{`"role`": `"user`", `"content`": `"$q1`"}]}"
$body2 = "{`"model`": `"openai/gpt-oss-20b`", `"messages`": [{`"role`": `"user`", `"content`": `"$q2`"}]}"
$body3 = "{`"model`": `"openai/gpt-oss-20b`", `"messages`": [{`"role`": `"user`", `"content`": `"$q3`"}]}"

Write-Host "--- Sending Q1 (Populating Cache) ---"
$res1 = Invoke-WebRequest -Uri 'http://localhost:8080/api/v1/chat/completions' -Method POST -Headers @{'Authorization'='Bearer my_secret_token'; 'Content-Type'='application/json'} -Body $body1 -UseBasicParsing -TimeoutSec 60
Write-Host "Q1 Cache Header: $($res1.Headers['X-Cache-Status'])"

Start-Sleep -Seconds 2

Write-Host "`n--- Sending Q2 (Different words, SAME intent) ---"
$res2 = Invoke-WebRequest -Uri 'http://localhost:8080/api/v1/chat/completions' -Method POST -Headers @{'Authorization'='Bearer my_secret_token'; 'Content-Type'='application/json'} -Body $body2 -UseBasicParsing -TimeoutSec 60
Write-Host "Q2 Cache Header: $($res2.Headers['X-Cache-Status']) (Should say HIT!)"

Start-Sleep -Seconds 2

Write-Host "`n--- Sending Q3 (Same keywords, DIFFERENT intent) ---"
$res3 = Invoke-WebRequest -Uri 'http://localhost:8080/api/v1/chat/completions' -Method POST -Headers @{'Authorization'='Bearer my_secret_token'; 'Content-Type'='application/json'} -Body $body3 -UseBasicParsing -TimeoutSec 60
Write-Host "Q3 Cache Header: $($res3.Headers['X-Cache-Status']) (Should be blank/MISS!)"
