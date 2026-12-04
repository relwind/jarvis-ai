# JARVIS: Supabase and local-first architecture

## Project

- Supabase project: `Jarvis`
- Project reference: `ekwjmmxynfuirkwqfzpl`
- Android repository branch: `jarvis-android-dev`

## Responsibility split

### Android device (works offline)
- Local speech recognition.
- Local LLM and conversation context.
- Installed skill manifests and local skill handlers.
- Permission checks and confirmation prompts.
- Execution of allowlisted Android capabilities.

### Supabase (network required)
- Public catalogue of published skills.
- Skill metadata, versions, compatibility and trust status.
- Optional account/profile and user-approved synchronization in a later phase.
- Optional backup/sync of user data only after the user opts in.

Supabase is not the assistant's brain and must never be required for core offline conversation.

## Skill security model

The catalogue stores declarative JSON manifests only. A manifest describes a skill and requests capabilities from a fixed allowlist; it is not executable code.

The Android app must:
1. Fetch only published catalogue entries.
2. Validate manifest structure, supported schema version and app compatibility.
3. Display publisher, version and requested capabilities.
4. Require explicit approval before installation and before sensitive actions.
5. Install into app-private storage and keep a local record of the installed version.
6. Never load arbitrary Kotlin, Java, DEX, native libraries, scripts or downloaded executable code from the catalogue.
7. Permit disable and uninstall, and retain an audit record for sensitive actions.

The local model may select a registered skill and propose structured arguments. A separate policy/permission layer validates every action; the model never grants itself permissions.

## Database

Migration: `supabase/migrations/20261204044948_create_jarvis_skill_catalog.sql`

Table: `public.jarvis_skills`

- Public clients can read published entries only.
- Public clients cannot insert, update or delete catalogue entries.
- RLS is enabled.
- Publishing and catalogue maintenance must happen through a trusted administrative process, not from the Android app.

## Offline behavior

If there is no Internet connection, JARVIS continues to use locally installed skills and the local model. Catalogue browsing, updates and cloud synchronization wait until connectivity returns.

## Not implemented yet

- Supabase Kotlin client integration in Android.
- Authentication or user profiles.
- Skill catalogue screen and download/update workflow.
- Skill manifest validator and allowlisted runtime.
- Signed package distribution (only after a secure package format is designed).

Do not add a Supabase service-role/secret key to the Android app or to the public repository. Use a publishable key for client access, with RLS enforcing the actual access rules.
