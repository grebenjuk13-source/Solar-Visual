# Mi6 — цільова схема SQLite

Поточний прототип зберігає частину даних у records.yml. Цей документ описує цільову нормалізовану схему, яка потребує реалізації та міграцій.

## clans
clan_id TEXT PRIMARY KEY; name TEXT NOT NULL; name_normalized TEXT NOT NULL UNIQUE; created_at TEXT NOT NULL; reputation INTEGER NOT NULL DEFAULT 0.

## clan_members_cache
player_uuid TEXT PRIMARY KEY; clan_id TEXT NOT NULL; role TEXT NOT NULL; synced_at TEXT NOT NULL. Кеш не є джерелом істини для підпису: роль перевіряється через ClanProvider.

## wars
war_id INTEGER PRIMARY KEY AUTOINCREMENT; attacker_clan_id TEXT NOT NULL; defender_clan_id TEXT NOT NULL; status TEXT NOT NULL; reason TEXT; created_by TEXT NOT NULL; created_at TEXT NOT NULL; resolved_at TEXT.

## treaties
treaty_id INTEGER PRIMARY KEY AUTOINCREMENT; type TEXT NOT NULL; clan_a_id TEXT NOT NULL; clan_b_id TEXT NOT NULL; status TEXT NOT NULL; terms TEXT NOT NULL; expires_at TEXT; created_at TEXT NOT NULL; signed_at TEXT; revoked_at TEXT.

## treaty_signatures
treaty_id INTEGER NOT NULL; clan_id TEXT NOT NULL; player_uuid TEXT NOT NULL; signed_at TEXT NOT NULL; PRIMARY KEY (treaty_id, clan_id).

## documents
document_id INTEGER PRIMARY KEY AUTOINCREMENT; document_type TEXT NOT NULL; subject_id INTEGER; title TEXT NOT NULL; body TEXT NOT NULL; created_by TEXT NOT NULL; created_at TEXT NOT NULL; status TEXT NOT NULL.

## document_events
event_id INTEGER PRIMARY KEY AUTOINCREMENT; document_id INTEGER NOT NULL; event_type TEXT NOT NULL; actor_uuid TEXT; details TEXT NOT NULL; created_at TEXT NOT NULL.

## diplomats
clan_id TEXT NOT NULL; player_uuid TEXT NOT NULL; appointed_by TEXT NOT NULL; appointed_at TEXT NOT NULL; PRIMARY KEY (clan_id, player_uuid).

## reputation_events
event_id INTEGER PRIMARY KEY AUTOINCREMENT; clan_id TEXT NOT NULL; delta INTEGER NOT NULL; reason TEXT NOT NULL; actor_uuid TEXT NOT NULL; created_at TEXT NOT NULL.

## archive_chests
world TEXT NOT NULL; x INTEGER NOT NULL; y INTEGER NOT NULL; z INTEGER NOT NULL; category TEXT NOT NULL; PRIMARY KEY (world, x, y, z).

## schema_version
version INTEGER PRIMARY KEY; applied_at TEXT NOT NULL.

Індекси: wars(status), wars(attacker_clan_id, defender_clan_id), treaties(status, expires_at), documents(document_type, created_at). Дати зберігати в ISO-8601 UTC. Увімкнути PRAGMA foreign_keys=ON. Зміна статусу, підпис і запис історії мають виконуватися в одній транзакції.
