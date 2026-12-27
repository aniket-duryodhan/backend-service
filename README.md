# Backend starter

Spring Boot 4.2.1, Java 17 and Postgres, with nothing about any particular problem in it.
`GET /` answers `{"status":"ok","postgres":"..."}` when the service can reach its database.

- `GET /actuator/health/liveness`: the process is running
- `GET /actuator/health/readiness`: it can also reach the database

This blank starter was made by Claude before the build began.

## 1. Run it on your Mac

Start Docker Desktop, then in this folder:

```
docker compose up -d
```

Open the folder in IntelliJ, set the project SDK to 17, run `StatusTest`, then run
`ServiceApplication` and open http://localhost:8080.

## 2. Put it on GitHub

Create an empty repository on GitHub, then:

```
git init
git add .
git commit -m "Blank Spring Boot and Postgres starter"
git branch -M main
git remote add origin <your repo url>
git push -u origin main
```

## 3. Put it live on Render

1. In the [Render dashboard](https://dashboard.render.com), go to Account Settings, then
   Git Deployment Credentials, then **Add credential**, and connect GitHub.
2. **+ New**, then Postgres. Choose the free plan and note the region.
3. **+ New**, then **Web Service**. Pick your repository and click **Connect**.
   Choose Docker, branch `main`, the **same region**, and the **Free** plan.
4. Add these environment variables from the database's **internal** connection details:
   `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`.
   `DB_HOST` is only the hostname, not the whole `postgres://` address.
5. Click **Deploy** and wait for **Live**. Then open the `onrender.com` link.

After that, every push to `main` should deploy again.

## Good to know

- Never commit the database password. It belongs only in Render's settings.
- The free service sleeps after 15 minutes without traffic, and waking takes about a minute or
  more. Open the link just before anyone reviews it.
- The free database expires after 30 days, with one per workspace
  ([Render's limits](https://render.com/docs/free)).
- Tables go in `src/main/resources/db/migration`, starting with `V1__something.sql`.
  Once a migration has run live, add a V2 instead of editing V1.

## Postgres, coming from MySQL

- Auto-increment: `id bigint generated always as identity primary key`
- Upsert: `insert ... on conflict (a, b) do update set name = excluded.name`
- Text comparison is case-sensitive, unlike MySQL's usual default
- After one statement fails, the whole transaction must be rolled back
- Use `timestamptz` for moments in time
