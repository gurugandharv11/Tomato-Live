# Screenshots

Store genuine screenshots captured from the running Tomato Live application (`http://localhost:8080` locally with `SPRING_PROFILES_ACTIVE=dev`) using these exact filenames so `README.md` renders them:

1. `01-command-center.png` — Sign in as `admin@tomato.live` / `DemoPass!123` and open **Command Center** (`#/`).
2. `02-live-dispatch-map.png` — Open **Live Dispatch Map** (`#/map`) showing real OpenStreetMap tiles, rider markers, and active route polylines.
3. `03-order-tracking.png` — Open **Live Tracking** (`#/tracking`) with an active order UUID showing status stepper, live GPS, and dynamic ETA.
4. `04-api-playground.png` — Open **API Playground** (`#/playground`) or Swagger UI (`http://localhost:8080/docs`) with an actual response.

**Security checklist before committing screenshots:**
- Do **not** include real production JWTs, database passwords, API keys, or webhook secrets in screenshots.
- Do **not** commit fabricated/mocked images.
