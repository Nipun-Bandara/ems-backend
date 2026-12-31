# 0005. Files go between the browser and object storage directly, by presigned URL

- Status: Accepted
- Date: avatars before item 27; receipts (item 35), CVs (item 38), issued letters (item 47)

## Context

Avatars, receipts, CVs and issued letters are files of up to a few MiB. Streaming them through the
BFF, the gateway and a service ties up request threads, memory and the gateway's timeouts, and
puts bytes through components that do not need to see them.

## Decision

- A service issues a **short-lived presigned PUT** (minutes; 5 for avatars) for one object key, with the exact
  content type and size signed, and `If-None-Match: *` so the object is **create-only**.
- The browser uploads straight to object storage. Then it asks the service to **finalise**: the
  service checks that this is the caller's latest unexpired upload and that the stored object's
  metadata matches what was signed, before recording the key.
- Downloads are short-lived presigned GETs, issued only after the service's own authorisation and,
  for documents, audit. Object keys are never returned by read APIs.
- Buckets are private: `ems-avatars`, `ems-documents`, `ems-attachments`
  ([file-storage.md](../file-storage.md)). Issued letter PDFs are written by document-service
  itself, read back and verified before issue ([flows](../architecture/flows.md#3-letter-request-reviewed-generation-issue)).

## Consequences

- No file bytes pass through the BFF, the gateway or a request thread.
- Storage must be reachable from browsers (CORS for the frontend origins, a public endpoint for
  signing) as well as from services.
- Metadata is checked, not content: an avatar is not decoded, a receipt is not virus-scanned.
- Abandoned uploads stay in the bucket until a lifecycle rule removes them; **no bucket backup or
  versioning is configured** ([limitations](../limitations.md)).

## Alternatives considered

- **Upload through the service** (multipart). Simplest to secure, but heavy on threads and
  memory, and the gateway's 30 s read timeout bounds file size by link speed.
