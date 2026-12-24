
# Flows (MVP)

This document describes the functional flows of the **Contact Backend** service in the MVP.

---

## Flow 1 — (Public) Create Contact Message

**Actor:** User (public)  
**Objective:** Send a message from the website form.  
**Input:** `email`, `subject`, `content`  
**Output:** `201 Created` + `id`, `createdAt`

### Steps
1. The user fills out the form at `/contact` and clicks **Send**.
2. The frontend makes a `POST /api/v1/contact/messages` request with the form payload.
3. The backend validates:
   - email format
   - min/max lengths for subject and content
4. The backend creates a `ContactMessage` with:
   - `status = NEW`
   - `createdAt/updatedAt`
   - (optional MVP+) `sourceIp`, `userAgent`, `contentHash`
5. The backend persists the message in the database.
6. The backend notifies the administrator.
7. The backend responds with `201 Created` and `{ id, createdAt }`.

### Acceptance Criteria
- The message is always saved if valid.
- The user response does not depend on notification success.
- No internal information (e.g., “email failed”) is exposed in the public response.

---

## Flow 2 — (Admin) List Messages

**Actor:** Administrator (authenticated)  
**Objective:** Retrieve a paginated list of messages, sorted from newest to oldest.

### Endpoint
- `GET /api/v1/admin/contact/messages`

### Optional Parameters
- `status` — Filter messages by status (`NEW`, `READ`, `ARCHIVED`, `SPAM`, `NOTIFICATION_FAILED`).

### Required Parameters
- `page` — Specifies which page of results to retrieve, starting from 0.
- `size` — Specifies the number of items per page.

Example:
- `/api/v1/admin/contact/messages?status=NEW&page=0&size=20`

### Steps
1. The administrator sends an authenticated request.
2. The backend verifies authentication credentials.
3. The backend queries the database, applying pagination and the status filter if provided.
4. The backend returns a list of message summaries, each containing:
   - `id`, `email`, `subject`, `status`, `createdAt`

### Acceptance Criteria
- The endpoint is secured and accessible only to authenticated administrators.
- Results are ordered by `createdAt` in descending order (newest first).
- Pagination and optional status filtering function as expected.

---
## Flow 3 — (Admin) Retrieve Detailed Message by ID

**Actor:** Administrator (authenticated)  
**Objective:** Retrieve a specific message with comprehensive details.

### Required Parameters
- `{id}` — The unique identifier of the message, provided in the request path.

Example:  
- `/api/v1/admin/contact/messages/ed816596-559d-49df-9235-619cb9dbd487`

### Steps
1. The administrator sends an authenticated request to the endpoint.
2. The backend verifies the administrator’s authentication credentials.
3. The backend queries the database to retrieve the message entity by its ID.
4. The backend returns a detailed message object containing:
   - `id`, `email`, `subject`, `content`, `status`, `revision`, `adminNote`, `sourceIp`, `userAgent`, `createdAt`, `updatedAt`

### Acceptance Criteria
- The endpoint is accessible only to authenticated administrators.
- The response includes all relevant message fields as listed above.
- If the message does not exist, an appropriate error response is returned.

---
## Flow 4 — (Admin) Manage a message

1. Use a valid ADMIN Bearer session on the private ingress. Read
   `GET /api/v1/admin/contact/messages/{id}` and keep its revision with the draft.
   Reading leaves the message unchanged.
2. Send `PATCH /api/v1/admin/contact/messages/{id}/management` with JSON.
   The required revision is a nonnegative integer. The required status is
   `NEW`, `READ`, `ARCHIVED` or `SPAM`. The client must send the current status
   even when changing only a note.

```json
{
  "revision": 0,
  "status": "READ",
  "adminNote": "Synthetic reply prepared"
}
```

Omitting `adminNote` preserves it. JSON `null` clears it. A string replaces it
verbatim, including an empty string. The maximum is 4,000 UTF-16 code units.
Unpaired surrogates and NUL cannot be stored. Reject duplicate or unknown keys,
coerced values and attempts to assign `NOTIFICATION_FAILED` with HTTP 400.

HTTP 200 returns `id`, `status`, `revision` and `updatedAt`. Every accepted edit,
including an identical action, advances the revision by one. No message content
or note is echoed, and editing publishes no event or notification.

HTTP 409 means the revision was stale, another transaction won during the write,
or the message is in the read-only `NOTIFICATION_FAILED` state. Keep the draft,
reload the detail and let the administrator reconcile before submitting again.
Never silently retry with the new revision. A missing message returns 404.
Unauthenticated and insufficiently privileged requests return 401 and 403 respectively.

### Compatibility and rollout

Previously `PATCH …/{id}/status` accepted an unversioned write, cleared an omitted
note and allowed any enum value. It is now an alias of `/management` with identical
checks. Old payloads without a revision get 400 before any write. Upgrade all
writers together. Running an old writer concurrently would bypass the check.

Flyway V4 adds a nonnegative bigint version to existing messages, initialized to
zero, without changing notes or timestamps. Review schema admission, backups,
restore and the authorized migration window before deploying. A runtime pinned
to V3 or a database role without DDL rights cannot apply this change on its own.
Do not roll back to an unversioned writer while editing is enabled.
