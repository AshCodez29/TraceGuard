# TraceGuard Frontend
React 18 + Vite + react-router. Design follows TraceGuard.html (dark/lime, light theme toggle).

    npm install
    npm run dev        # http://localhost:5173  (/api is proxied to http://localhost:8080)

The Vite development server forwards `/api` to the backend and preserves the path. Set `VITE_API_BASE_URL` only for production deployments that do not provide same-origin API routing (see `.env.example`). Contract: backend `FRONTEND_INTEGRATION_GUIDE.md`.
Auth: `accessToken` kept in sessionStorage, sent as `Authorization: Bearer`; 401 signs out, 403 shows a message.
Role checks in the UI are convenience only; the backend enforces permissions.
AI recommendations are available from the Findings page and require an explicit user action; retrieval alone never triggers generation. The backend has no dedicated AI explanation, traceability, report/download, evaluation, or fix-application endpoint.
