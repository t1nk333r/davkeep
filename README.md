<img src="docs/icon.png" alt="" width="96" align="left" hspace="12" vspace="4">

# DAVKeep

[davkeep.app](https://davkeep.app) · Android only

An Android CalDAV/CardDAV sync provider that can attach **arbitrary HTTP headers**
and/or a **client certificate** per account.

The application id is `app.davkeep`. It was `xyz.satr.davprovider` up to 0.4.4:
Android binds every synced row to the account type, so the rename ships as a
separate app rather than an update. Export the accounts from the old one, import
them into this one, then uninstall the old one.

Download the latest build from the
[releases page](https://github.com/t1nk333r/dav-provider-android/releases). The design is
specified in [`docs/spec/v1.md`](docs/spec/v1.md), the reference for what the code is
meant to do.

<p align="center">
  <img src="docs/screenshots/account.png" width="300" alt="An account with its certificate line, its sync interval and four collections. Two are synced and two are not selected.">
  <img src="docs/screenshots/removal.png" width="300" alt="The Disconnect dialog. It says the address, the credentials and the Collection selection are removed and the synced contacts and events stay, with a checkbox to delete them too.">
</p>

## What it does

- Custom HTTP headers on every request, per account, and client certificates from the
  KeyChain or an imported PKCS#12 archive
- Contacts and calendar through the platform sync adapter, with collection discovery,
  CTag/ETag change detection and batched multiget
- **Edits go back only where you allow them.** Every Collection starts read-only, and the
  server stays the source of truth. Turn on "Send edits made on this phone to the server"
  for a Collection, and DAVKeep sends your edits to it. If the server changed the same item
  first, the server's version wins.
- Failures that name the HTTP status, the first line of the response body, and whether a
  client certificate was sent. That last fact is what separates "no certificate was sent"
  from "the certificate was rejected".
- A log of recent runs, one row per run, with search, filters and share. It folds repeats
  together and never stores header values, passwords or tokens.
- Per-account scheduling, an unmetered-only mode, and a battery prompt that appears only
  with evidence of late syncs
- **Disconnect keeps what it synced.** The account stays, reading as Disconnected, until
  you delete it. The rows belong to the account, so an account that goes takes them with
  it.
- **Nothing overwritten by accident.** The label is the Android account name, so a form
  matching an existing account would replace its address, password, certificate and
  selection. It refuses and names the account instead.

Adding one, and what removal leaves behind:

<p align="center">
  <img src="docs/screenshots/setup.png" width="300" alt="The Add account page with a server address and a label. The headers, certificate and credentials are folded behind Sign-in.">
  <img src="docs/screenshots/disconnected.png" width="300" alt="A disconnected account that kept its data. Its card offers Set up again and Delete.">
</p>

The log is in [`docs/screenshots/`](docs/screenshots), dark and light. These screenshots
show an older build and will be retaken. Not built: tasks, free-busy and sharing.

## Why

Mainstream Android DAV clients cannot send arbitrary request headers. That makes a DAV
server behind an identity-aware proxy unreachable from Android without putting the server
on the open internet or running a system-wide VPN. Cloudflare Access with service tokens,
for example, expects `CF-Access-Client-Id` and `CF-Access-Client-Secret`. Client certificate
setups are possible but fail opaquely.

This project aims at that gap only, not at replacing a DAV client generally.

## Shape

A sync adapter writing into the platform providers, so existing calendar and contacts
apps see the data unchanged: `ContactsContract` for contacts, one account per address
book, and `CalendarContract` for events.

**Must have:** custom headers on every request (`PROPFIND`, `REPORT`, `PUT`, `DELETE`,
`OPTIONS`); a certificate from the KeyChain, with or without password auth; basic auth
alongside either; an explicit base URL, with optional `.well-known` discovery from a
given root; and failures naming the status, the body's first line and whether a client
certificate was sent.

**Not doing:** VTODO, a web UI or server component, CalDAV scheduling, free-busy,
sharing or ACLs.

## Approach

A standalone app rather than a fork, which would mean tracking upstream forever. The
protocol layer is [`dav4jvm`](https://github.com/bitfireAT/dav4jvm), which supplies
request construction and XML parsing but **no sync algorithm**: the engine, the change
detection and the provider writes are this project's own.

This repo was built to answer one question: does an identity-aware proxy honour
service-token headers on `PROPFIND` and `REPORT`, not just on the methods it recognises?
The answer is **yes**. A wrong token is redirected to the proxy's login page, so the passes are
attributable to the credential rather than to the proxy ignoring unfamiliar methods.

## Repo conventions

Agent/tooling conventions live in [`AGENTS.md`](./AGENTS.md) and `docs/agents/`.

## What it looks like

| Accounts | A Collection |
|---|---|
| ![](docs/shots/1.png) | ![](docs/shots/2.png) |
| **Setup** | **Log** |
| ![](docs/shots/3.png) | ![](docs/shots/4.png) |

Taken against `dav.example.com`, a throwaway server that exists for these
screenshots. Never point a screenshot at a real one: the account card, every
Collection's URL and the whole log screen name the host.

## Licence

GPL-3.0-or-later. See [LICENSE](LICENSE).

The app talks only to the servers you configure: no analytics, no ads, no
update check, no network use that you did not ask for.
