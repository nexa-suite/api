# Migration regression fixtures

Compressed OpenAPI snapshots used by the exact-hash migration regression test.
The manifest in `docs/openapi/migrations/v2.0.1.json` records their original
commit identifiers, raw SHA256 and expected findings. These fixtures preserve
checker coverage without requiring old Git objects in the new repository.
They are historical test inputs; they do not approve any current migration.
