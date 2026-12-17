# ResearchZosho one-line installer for Windows.
#
# ASCII ONLY, on purpose. Windows PowerShell 5.1 reads a BOM-less .ps1 in the system codepage, so a
# UTF-8 dash arrives as three odd characters that can break string parsing lines later.
#
#   irm https://researchzosho.org/install.ps1 | iex
#
# Downloads the release from GitHub, checks it against the release's own SHA256SUMS, and installs it.
# Only this script comes from wherever you fetched it. The program and the checksums both come from
# the same GitHub release, so this script cannot hand you something those checksums do not match.
#
#   $env:RESEARCHZOSHO_VERSION = '0.1.0'    a specific release instead of the latest
#   $env:RESEARCHZOSHO_PREFIX  = 'C:\Tools' where to install (default: %LOCALAPPDATA%\Programs)
$ErrorActionPreference = 'Stop'

$repo = 'Wyrdsekai/researchzosho'
$base = $env:RESEARCHZOSHO_DOWNLOAD_BASE        # test hook; empty means GitHub
$prefix = if ($env:RESEARCHZOSHO_PREFIX) { $env:RESEARCHZOSHO_PREFIX }
          else { Join-Path $env:LOCALAPPDATA 'Programs' }

# One plain line, not a PowerShell error record: this is the first thing a new user sees from us.
function Die($m) { [Console]::Error.WriteLine("researchzosho: $m"); exit 1 }

# Java 21 or newer on the machine gets the small tarball. Without it -- or with $env:RESEARCHZOSHO_RUNTIME set -- the
# x64 build that carries its own Java runtime is installed instead.
$javaOk = $false; $jv = 0
$java = Get-Command java -ErrorAction SilentlyContinue
if ($java) {
    # java prints its version to stderr, which Stop treats as an error; relax it for this one call.
    $jvLine = & { $ErrorActionPreference = 'Continue'; (& java -version) 2>&1 | Select-Object -First 1 }
    $jv = "$jvLine" -replace '.*version "(\d+).*', '$1'
    if ([int]$jv -ge 21) { $javaOk = $true }
}
$runtime = ''
if ($env:RESEARCHZOSHO_RUNTIME -or -not $javaOk) {
    $arch = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture
    if ("$arch" -eq 'X64') { $runtime = 'windows-x64' }
    elseif (-not $java) { Die "java not found, and there is no build with its own runtime for Windows $arch. ResearchZosho needs Java 21 or newer on PATH (https://adoptium.net)" }
    else { Die "java $jv found, and there is no build with its own runtime for Windows $arch. ResearchZosho needs 21 or newer" }
}

$ver = $env:RESEARCHZOSHO_VERSION
if (-not $ver -and -not $base) {
    $rel = Invoke-RestMethod "https://api.github.com/repos/$repo/releases/latest"
    $ver = $rel.tag_name -replace '^v', ''
    if (-not $ver) { Die 'could not find the latest release. Set RESEARCHZOSHO_VERSION' }
}
if (-not $base) { $base = "https://github.com/$repo/releases/download/v$ver" }

$tar = "researchzosho-$ver.tar.gz"
if ($runtime) { $tar = "researchzosho-$ver-$runtime.tar.gz"; Write-Host "researchzosho: installing the $runtime build, which carries its own Java runtime" }
$tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("researchzosho-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $tmp | Out-Null
try {
    Write-Host "researchzosho: downloading $tar"
    try { Invoke-WebRequest "$base/$tar" -OutFile "$tmp\$tar" -UseBasicParsing }
    catch { if ($runtime) { Die "download failed: $base/$tar`n  This release may carry no build with its own runtime for $runtime. Install Java 21 or newer (https://adoptium.net) and run this again." } else { Die "download failed: $base/$tar ($_)" } }
    Invoke-WebRequest "$base/SHA256SUMS" -OutFile "$tmp\SHA256SUMS" -UseBasicParsing

    # A download that does not match is not installed.
    $line = Get-Content "$tmp\SHA256SUMS" | Where-Object { $_ -match [regex]::Escape($tar) } | Select-Object -First 1
    if (-not $line) { Die "$tar is not listed in SHA256SUMS" }
    $expect = ($line -split '\s+')[0].ToLower()
    $actual = (Get-FileHash "$tmp\$tar" -Algorithm SHA256).Hash.ToLower()
    if ($expect -ne $actual) { Die "checksum mismatch for $tar. Refusing to install`n  expected $expect`n  got      $actual" }
    Write-Host 'researchzosho: checksum verified'

    # The install keeps its versions side by side: each in versions\<version>, current.txt naming the one that runs, and the
    # launchers in bin\ running that one. researchzosho update installs the next version beside it and rewrites the name, and
    # researchzosho update back writes the one before. An install from before 0.7.2 (bin\ and lib\ at the top) moves into versions\ first.
    $dest = Join-Path $prefix 'researchzosho'
    $versions = Join-Path $dest 'versions'
    New-Item -ItemType Directory -Path $versions -Force | Out-Null
    if ((Test-Path (Join-Path $dest 'lib')) -and -not (Test-Path (Join-Path $dest 'current.txt'))) {
        $jar = Get-ChildItem (Join-Path $dest 'lib') -Filter 'librarian-*.jar' -ErrorAction SilentlyContinue | Select-Object -First 1
        $old = if ($jar -and $jar.Name -match '^librarian-(\d+\.\d+\.\d+)\.jar$') { $Matches[1] } else { '' }
        try {
            if ($old -and $old -ne $ver -and -not (Test-Path (Join-Path $versions $old))) {
                New-Item -ItemType Directory -Path (Join-Path $versions $old) -Force | Out-Null
                foreach ($n in @('bin', 'lib', 'jre', 'README.md', 'LICENSE')) { $p = Join-Path $dest $n; if (Test-Path $p) { Move-Item -LiteralPath $p -Destination (Join-Path (Join-Path $versions $old) $n) } }
            }
            foreach ($n in @('bin', 'lib', 'jre', 'README.md', 'LICENSE')) { $p = Join-Path $dest $n; if (Test-Path $p) { Remove-Item -Recurse -Force -LiteralPath $p } }
        } catch { Die "the install at $dest is in use: close every program that runs ResearchZosho (the service: researchzosho service uninstall) and run this again ($_)" }
    }
    $unpack = Join-Path $tmp 'x'
    New-Item -ItemType Directory -Path $unpack | Out-Null
    tar -xzf "$tmp\$tar" -C $unpack          # unpacks a top-level 'researchzosho'
    $here = Join-Path $versions $ver
    if (Test-Path $here) { Remove-Item -Recurse -Force $here }
    Move-Item -LiteralPath (Join-Path $unpack 'researchzosho') -Destination $here
    [System.IO.File]::WriteAllText((Join-Path $dest 'current.txt'), "$ver`r`n")
    New-Item -ItemType Directory -Path (Join-Path $dest 'bin') -Force | Out-Null
    foreach ($name in @('researchzosho', 'zosho')) {
        $text = "@echo off`r`nrem ResearchZosho: runs the version that current.txt names. researchzosho update installs a new version beside it in versions\ and rewrites the name.`r`nsetlocal`r`nset `"RZ_ROOT=%~dp0..`"`r`nset /p RZ_VERSION=<`"%RZ_ROOT%\current.txt`"`r`nendlocal & call `"%~dp0..\versions\%RZ_VERSION%\bin\$name.bat`" %*`r`nexit /b %ERRORLEVEL%`r`n"
        [System.IO.File]::WriteAllText((Join-Path (Join-Path $dest 'bin') "$name.bat"), $text, [System.Text.Encoding]::ASCII)
    }
    # two versions are kept: this one and the newest before it, the way back
    $others = @(Get-ChildItem $versions -Directory | Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' -and $_.Name -ne $ver } | Sort-Object { [version]$_.Name })
    if ($others.Count -gt 1) { $others[0..($others.Count - 2)] | ForEach-Object { Remove-Item -Recurse -Force -LiteralPath $_.FullName -ErrorAction SilentlyContinue } }

    $bin = Join-Path $dest 'bin'
    $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
    if ($userPath -notlike "*$bin*") {
        [Environment]::SetEnvironmentVariable('Path', "$bin;$userPath", 'User')
        Write-Host "researchzosho: added $bin to your user PATH (open a new terminal to pick it up)"
    }
    Write-Host "researchzosho: installed $dest"
    & "$bin\researchzosho.bat" --version
    # DO_NOT_TRACK on the install command: the install count is off before the program makes its first check (0.8.8)
    if ($env:DO_NOT_TRACK -and $env:DO_NOT_TRACK -ne '0') { & "$bin\researchzosho.bat" settings set install_count off }
    Write-Host "`nnext:  researchzosho setup      # a few questions, then your first document and your first answer"
    # it updates itself unless the person says no (2026-12-16): said where it is installed, with the one command that turns it off
    Write-Host "`nResearchZosho updates itself: a new release is installed beside this one within a day of coming out, and runs"
    Write-Host "from the next start; a version that does not start or answer is gone back from by itself."
    Write-Host "To update only by hand: researchzosho update auto off"
    # what the program's check for a newer version sends, and why: said here, and by the program itself before it sends anything (0.8.8)
    Write-Host ""
    Write-Host 'ResearchZosho checks researchzosho.org for a newer version once a day (sooner only to try again after a check'
    Write-Host 'that failed), and when you run researchzosho update. The check sends the version you run and your system (such'
    Write-Host 'as Linux on x64). When the site does not answer, and once a week, GitHub is asked for the latest release as'
    Write-Host 'well. When ResearchZosho is installed, when it updates, and once a month after that, the check to'
    Write-Host 'researchzosho.org also sends a random id made for this install, at most once a day. The site notes the country'
    Write-Host 'the request came from and keeps it with the id. It does not keep your IP address: the web server''s log holds a'
    Write-Host 'shortened address, enough for the country, for 14 days. We count installs in use by version, system and'
    Write-Host 'country to know which versions and systems to keep supporting, how fast a fix reaches people, and which'
    Write-Host 'languages and countries'' sources to work on. Nothing from your library is sent. To turn the count off:'
    Write-Host 'researchzosho settings set install_count off (or set DO_NOT_TRACK=1).'
    Write-Host 'What is kept, and for how long: https://researchzosho.org/privacy.html'
} finally {
    Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
}
