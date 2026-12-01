# Run and publish from D:

The working project is `D:\ChatGPT\SYSTEM DESIGN 2\distributed-rate-limiter`.

## Run locally

Start Docker Desktop and wait for its engine to run. In PowerShell 7:

```powershell
Set-Location 'D:\ChatGPT\SYSTEM DESIGN 2\distributed-rate-limiter'
docker info
docker compose up --build -d
docker compose ps
docker compose logs --tail=30 app
```

Choose an algorithm in `src/main/resources/application.properties`, then rebuild with the same Compose command. Supported values are `TOKEN_BUCKET`, `LEAKY_BUCKET`, `FIXED_WINDOW`, `SLIDING_WINDOW_LOG`, and `SLIDING_WINDOW_COUNTER`.

```powershell
$body = @{ clientId = 'd_drive_example'; operation = 'STANDARD' } | ConvertTo-Json -Compress
$response = Invoke-WebRequest -SkipHttpErrorCheck -Uri 'http://localhost:8080/api/check' -Method Post -ContentType 'application/json' -Body $body
$response.StatusCode
$response.Content
```

A fresh client gets HTTP 200. Responses identify the algorithm. The application accepts POST requests at `/api/check`; it has no frontend page.

Stop containers while retaining database data:

```powershell
docker compose down
```

## Publish only this project to GitHub

The `SYSTEM DESIGN 2` folder is a Git repository containing several projects. Create a separate publishing copy on D: if you want a repository containing only the rate limiter:

```powershell
$sourceDirectory = 'D:\ChatGPT\SYSTEM DESIGN 2\distributed-rate-limiter'
$publishDirectory = 'D:\ChatGPT\GitHub\distributed-rate-limiter'
if (Test-Path -LiteralPath $publishDirectory) {
    throw 'The publishing copy already exists. Continue working in that existing copy.'
}
New-Item -ItemType Directory -Path 'D:\ChatGPT\GitHub' -Force | Out-Null
Copy-Item -LiteralPath $sourceDirectory -Destination $publishDirectory -Recurse
Set-Location $publishDirectory
git init -b main
git config user.name 'Your Name'
git config user.email 'your-email@example.com'
git add .
git status
git commit -m 'Add configurable rate limiter with five algorithms'
```

Replace the example name and email with your commit identity. `.gitignore` excludes Maven output, local environment files, and editor settings.

Create an empty repository called `distributed-rate-limiter` on GitHub. Do not initialize it with a README, license, or .gitignore. Replace `YOUR_GITHUB_USERNAME` below:

```powershell
git remote add origin https://github.com/YOUR_GITHUB_USERNAME/distributed-rate-limiter.git
git remote -v
git push -u origin main
```

Complete GitHub authentication if prompted. After publishing, use the D: publishing copy as your working copy so future edits belong to that repository:

```powershell
Set-Location 'D:\ChatGPT\GitHub\distributed-rate-limiter'
git add .
git diff --cached
git commit -m 'Describe the change'
git push
```

These instructions do not create a repository or push automatically. GitHub stores source code; running the application still requires Docker Compose on the machine that hosts it.
