#Requires -Version 5.1
<#
.SYNOPSIS
  Forgejo helper for Boss-Progression (replacement for the Roo-Code forgejo MCP server).
  Covers the approved issue operations: list, show, create, comment, update, close, reopen.
  Token comes from $env:FORGEJO_TOKEN (fallback: reads .roo\mcp.json).

.EXAMPLE
  .\tools\forgejo.ps1 list                  # open issues
  .\tools\forgejo.ps1 show 53               # issue #53 incl. comments
  .\tools\forgejo.ps1 create -Title "..." -Body "..." -Labels "backend,testing"
  .\tools\forgejo.ps1 comment 53 -Text "verification: ..."
  .\tools\forgejo.ps1 close 53
  .\tools\forgejo.ps1 update 53 -Title "new title"
#>
param(
    [Parameter(Position = 0)][string]$Action = 'list',
    [Parameter(Position = 1)][string]$Index,
    [string]$Title,
    [string]$Body,
    [string]$Text,
    [string]$Labels
)

$ErrorActionPreference = 'Stop'
$BaseUrl = 'https://forgejo.home.roehlich.eu:30142'
$Repo    = 'blindgaenger/Boss-Progression'

if (-not $env:FORGEJO_TOKEN) {
    $mcpPath = Join-Path $PSScriptRoot '..\.roo\mcp.json'
    if (Test-Path $mcpPath) {
        $mcp = Get-Content $mcpPath -Raw | ConvertFrom-Json
        $arg = $mcp.mcpServers.forgejo.args
        $prefix = 'FORGEJO_ACCESS_TOKEN='
        foreach ($a in $arg) {
            if ($a.StartsWith($prefix)) { $env:FORGEJO_TOKEN = $a.Substring($prefix.Length) }
        }
    }
}
if (-not $env:FORGEJO_TOKEN) { throw 'No token: set $env:FORGEJO_TOKEN or keep .roo\mcp.json.' }

$H = @{ Authorization = "token $($env:FORGEJO_TOKEN)"; 'Content-Type' = 'application/json' }
$Api = "$BaseUrl/api/v1/repos/$Repo"

function Invoke-Json($Method, $Uri, $Obj) {
    if ($Obj) { return Invoke-RestMethod -Method $Method -Uri $Uri -Headers $H -Body ($Obj | ConvertTo-Json -Depth 5) }
    else      { return Invoke-RestMethod -Method $Method -Uri $Uri -Headers $H }
}

switch ($Action) {
    'list' {
        $state = if ($Index) { $Index } else { 'open' }
        (Invoke-Json 'GET' "$Api/issues?state=$state&type=issues&limit=50" $null) |
            ForEach-Object { "#$($_.number) [$($_.state)] $($_.title)" }
    }
    'show' {
        $i = Invoke-Json 'GET' "$Api/issues/$Index" $null
        $labels = ($i.labels | ForEach-Object { $_.name }) -join ', '
        "#$($i.number) [$($i.state)] $($i.title)  (labels: $labels)"
        "---"
        $i.body
        "--- comments:"
        (Invoke-Json 'GET' "$Api/issues/$Index/comments?limit=50" $null) |
            ForEach-Object { "[$($_.user.login) @ $($_.created_at)]`n$($_.body)`n" }
    }
    'create' {
        if (-not $Title) { throw '-Title required' }
        $payload = @{ title = $Title; body = $Body }
        if ($Labels) { $payload.labels = ($Labels -split ',' | ForEach-Object { $_.Trim() }) }
        $i = Invoke-Json 'POST' "$Api/issues" $payload
        "Created: Issue #$($i.number) - $($i.title)"
    }
    'comment' {
        if (-not $Text) { throw '-Text required' }
        $null = Invoke-Json 'POST' "$Api/issues/$Index/comments" @{ body = $Text }
        "Comment posted on issue #$Index."
    }
    'update' {
        $payload = @{}
        if ($Title) { $payload.title = $Title }
        if ($Body)  { $payload.body  = $Body }
        $null = Invoke-Json 'PATCH' "$Api/issues/$Index" $payload
        "Issue #$Index updated."
    }
    'close' {
        $null = Invoke-Json 'PATCH' "$Api/issues/$Index" @{ state = 'closed' }
        "Issue #$Index closed."
    }
    'reopen' {
        $null = Invoke-Json 'PATCH' "$Api/issues/$Index" @{ state = 'open' }
        "Issue #$Index reopened."
    }
    default { throw "Unknown action: $Action (list|show|create|comment|update|close|reopen)" }
}