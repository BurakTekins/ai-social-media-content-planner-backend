# Studio pilot: initial poster and PDF flow

This initial slice is disabled by default. Set `STUDIO_ENABLED=true`, `STUDIO_PASSWORD` to a secret, and `STUDIO_ORIGIN` to the exact browser origin (for example `http://localhost:8080`). Session cookies require HTTPS by default; set `STUDIO_COOKIE_SECURE=false` only for local HTTP. Requests that mutate data require the matching `Origin` header. Protect the legacy API behind an authenticated gateway before exposing the application externally.

Example using a local server and `jq`:

```sh
origin=http://localhost:8080
curl -sS -c cookies.txt -H "Origin: $origin" -H 'Content-Type: application/json' \
  -d '{"password":"YOUR_PASSWORD"}' "$origin/api/studio/v1/session"
poster=$(curl -sS -b cookies.txt -H "Origin: $origin" -H 'Idempotency-Key: poster-0001' \
  -F 'file=@poster.png;type=image/png' "$origin/api/studio/v1/assets" | jq -r .id)
pdf=$(curl -sS -b cookies.txt -H "Origin: $origin" -H 'Idempotency-Key: program-0001' \
  -F 'file=@program.pdf;type=application/pdf' "$origin/api/studio/v1/assets" | jq -r .id)
body=$(jq -n --arg poster "$poster" --arg pdf "$pdf" '{brief:"Use the poster",sources:[{kind:"CANVA",designUrl:"https://www.canva.com/design/example/edit",assetId:$poster},{kind:"DOCUMENT",assetId:$pdf}]}')
draft=$(curl -sS -b cookies.txt -H "Origin: $origin" -H 'Idempotency-Key: create-0001' \
  -H 'Content-Type: application/json' -d "$body" "$origin/api/studio/v1/drafts")
id=$(printf '%s' "$draft" | jq -r .id)
revision=$(printf '%s' "$draft" | jq -r .revisionId)
edit=$(jq -n --arg revision "$revision" '{revisionId:$revision,caption:"See you on Saturday!"}')
curl -sS -b cookies.txt -X PATCH -H "Origin: $origin" -H 'Idempotency-Key: edit-0001' \
  -H 'Content-Type: application/json' -d "$edit" "$origin/api/studio/v1/drafts/$id"
curl -sS -b cookies.txt "$origin/api/studio/v1/drafts/$id"
```

Current slice supports PDF, DOCX, UTF-8 text, PNG and JPEG uploads, Canva, document, web URL, photo and text draft sources, and edits to brief, sources, caption, overlay and selected image. It does not yet implement the rest of the Studio contract: other media and edit types, AI generation and budget handling, customer reviews, video, publication or metrics. Asset preview URLs are short-lived and require the operator session; call `readAsset` to renew one. This workflow does not call an AI or social provider.

Migration V15 and the internal caption-quote and acceptance services provide revision-bound estimates, reservations and queued job records. They are not connected to HTTP quote acceptance, a worker, provider billing, or reconciliation yet; do not treat queued fixture records or estimates as actual spend. The internal quote service requires a configured text provider, model, brand and an existing budget record.
