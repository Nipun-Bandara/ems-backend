# 0006. AI may draft letters; only a human-approved, verified PDF is issued

- Status: Accepted
- Date: items 45–47

## Context

HR writes employment, salary and visa letters. A language model can draft them quickly, but it
can invent facts, and sending employee data to a third party needs care. An issued letter is a
legal document.

## Decision

- **Facts never go to the model.** A draft is built from the approved template version. The AI
  generator (Anthropic Messages API, structured output) sees the letter type, the template with
  its placeholder names and, unless turned off, the employee's purpose text. Names, dates, ids and
  other facts are filled in afterwards by the service from the facts snapshot HR approved. A
  missing fact fails the draft; it is never guessed.
- **AI is off by default** (`LETTER_AI_ENABLED=false`) and needs a server-side key and an
  outbound HTTPS rule. The deterministic template generator always works.
- **A human approves an exact draft version.** Drafts are immutable versions labelled by source
  (`TEMPLATE`, `AI`, `HR_EDIT`) and keep the AI-assisted label through edits. Any newer draft
  withdraws the approval. Nobody reviews, generates, approves or issues their own request.
- **Only a verified render of the approved draft is issued.** The PDF is stored create-only, read
  back, checked page by page, and checked again (hash, size, structure) in the issue transaction.

## Consequences

- An AI error can cost HR time but cannot reach an employee without a person approving it.
- Generation runs in durable jobs with leases, retries and timeouts, so a slow or failing provider
  never blocks a request thread, and a stopped worker's job is taken over.
- Enabling AI in an environment needs an egress rule to the provider; none exists in the
  overlays today ([deployment.md](../deployment.md)).

## Alternatives considered

- **Send facts to the model** for more natural letters: rejected for data minimisation and
  because facts must be exact.
- **Auto-issue AI drafts below a confidence threshold:** rejected; there is no reliable signal,
  and letters are legal documents.
