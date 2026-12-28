# Shows the comment of service accounts in AD. Read-only: it only searches, it changes nothing.
# Uses built-in Windows features. No AD module or install is needed.

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.DirectoryServices
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
$cfgFile = Join-Path $env:APPDATA 'ad-status-settings.json'

# Makes a typed name safe inside an LDAP filter. * still works as a wildcard.
function Protect-Filter($s) {
    $s.Replace('\', '\5c').Replace('(', '\28').Replace(')', '\29')
}

function Get-First($result, $name) {
    if ($result.Properties.Contains($name) -and $result.Properties[$name].Count -gt 0) {
        return $result.Properties[$name][0]
    }
    return $null
}

function Convert-Result($r) {
    $comment = @($r.Properties['comment']) -join '; '
    if ([string]::IsNullOrWhiteSpace($comment)) { $comment = '(no comment returned)' }
    [pscustomobject]@{ Name = Get-First $r 'cn'; Comment = $comment }
}

function Find-Account($root, $name) {
    $n = Protect-Filter $name
    $s = New-Object System.DirectoryServices.DirectorySearcher($root)
    $s.Filter = "(&(objectClass=user)(|(cn=$n)(sAMAccountName=$n)))"
    $s.SearchScope = 'Subtree'
    $s.PageSize = 200
    foreach ($a in 'cn', 'comment') { [void]$s.PropertiesToLoad.Add($a) }
    $all = $s.FindAll()
    try { foreach ($r in $all) { Convert-Result $r } }
    finally { $all.Dispose(); $s.Dispose() }
}

function Connect-Ou($server, $ou, $user, $password) {
    $auth = [System.DirectoryServices.AuthenticationTypes]'Secure, Signing, Sealing'
    $root = New-Object System.DirectoryServices.DirectoryEntry("LDAP://$server/$ou", $user, $password, $auth)
    try { $root.psbase.RefreshCache() }
    catch { throw "Could not open the OU. Check the server, OU path, user and password. Details: $($_.Exception.Message)" }
    return $root
}

# ---------- Window ----------
[System.Windows.Forms.Application]::EnableVisualStyles()
$form = New-Object System.Windows.Forms.Form
$form.Text = 'AD comment check'
$form.ClientSize = New-Object System.Drawing.Size(620, 600)
$form.MinimumSize = $form.Size
$form.StartPosition = 'CenterScreen'
$form.Font = New-Object System.Drawing.Font('Segoe UI', 10)

function Add-Label($text, $y) {
    $l = New-Object System.Windows.Forms.Label
    $l.Text = $text
    $l.SetBounds(16, ($y + 3), 150, 24)
    $form.Controls.Add($l)
}
function Add-Box($text, $y, $value) {
    Add-Label $text $y
    $t = New-Object System.Windows.Forms.TextBox
    $t.SetBounds(170, $y, 434, 26)
    $t.Anchor = 'Top, Left, Right'
    $t.Text = [string]$value
    $form.Controls.Add($t)
    return $t
}

$cfg = $null
if (Test-Path $cfgFile) { try { $cfg = Get-Content $cfgFile -Raw | ConvertFrom-Json } catch { } }

$boxServer = Add-Box 'LDAP server' 16 $cfg.server
$boxOu     = Add-Box 'OU path' 50 $cfg.ou
$boxUser   = Add-Box 'User (DOMAIN\user)' 84 $cfg.user
$boxPass   = Add-Box 'Password' 118 ''
$boxPass.UseSystemPasswordChar = $true

$boxNames = Add-Box 'Service names,' 160 ''
Add-Label 'one per line' 184
$boxNames.Multiline = $true
$boxNames.AcceptsReturn = $true
$boxNames.ScrollBars = 'Vertical'
$boxNames.Height = 110

$button = New-Object System.Windows.Forms.Button
$button.Text = 'Show comments'
$button.SetBounds(170, 282, 150, 34)
$form.Controls.Add($button)

$grid = New-Object System.Windows.Forms.DataGridView
$grid.SetBounds(16, 330, 588, 210)
$grid.Anchor = 'Top, Bottom, Left, Right'
$grid.ReadOnly = $true
$grid.AllowUserToAddRows = $false
$grid.RowHeadersVisible = $false
$grid.AutoSizeColumnsMode = 'Fill'
$grid.BackgroundColor = [System.Drawing.Color]::White
[void]$grid.Columns.Add('service', 'Service')
[void]$grid.Columns.Add('comment', 'Comment')
$form.Controls.Add($grid)

$status = New-Object System.Windows.Forms.Label
$status.SetBounds(16, 548, 588, 44)
$status.Anchor = 'Bottom, Left, Right'
$form.Controls.Add($status)

$button.Add_Click({
    $root = $null
    $grid.Rows.Clear()
    $names = @($boxNames.Lines | ForEach-Object { $_.Trim() } | Where-Object { $_ } | Select-Object -Unique)
    $server = $boxServer.Text.Trim(); $ou = $boxOu.Text.Trim(); $user = $boxUser.Text.Trim()
    if (-not $server -or -not $ou -or -not $user -or -not $boxPass.Text -or $names.Count -eq 0) {
        $status.Text = 'Please fill in every box.'
        return
    }
    $button.Enabled = $false
    $status.Text = 'Searching...'
    $form.Refresh()
    try {
        $root = Connect-Ou $server $ou $user $boxPass.Text
        # The password is never saved.
        @{ server = $server; ou = $ou; user = $user } | ConvertTo-Json | Set-Content $cfgFile
        foreach ($n in $names) {
            try { $found = @(Find-Account $root $n) }
            catch { [void]$grid.Rows.Add($n, "SEARCH FAILED: $($_.Exception.Message)"); continue }
            if ($found.Count -eq 0) { [void]$grid.Rows.Add($n, 'NOT FOUND under this OU'); continue }
            foreach ($f in $found) { [void]$grid.Rows.Add([string]$f.Name, [string]$f.Comment) }
        }
        $status.Text = 'Done.'
    }
    catch { $status.Text = $_.Exception.Message }
    finally {
        if ($root) { $root.Dispose() }
        $button.Enabled = $true
    }
})

$form.Add_Shown({ if ($boxServer.Text) { $boxPass.Focus() } else { $boxServer.Focus() } })
[void]$form.ShowDialog()
$form.Dispose()
