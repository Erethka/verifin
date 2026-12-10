"""Keep seven daily, root-owned SQLite snapshots."""

import sqlite3
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path


def create_backup(source_path, directory):
    name = datetime.now(timezone.utc).strftime('bills-%Y%m%d.sqlite3')
    destination = directory / name
    with closing(sqlite3.connect(source_path.resolve().as_uri() + '?mode=ro', uri=True)) as source:
        with closing(sqlite3.connect(destination)) as target:
            source.backup(target)
    for stale in sorted(directory.glob('bills-????????.sqlite3'), reverse=True)[7:]:
        stale.unlink()


if __name__ == '__main__':
    create_backup(Path('/var/lib/verifin-sync/bills.sqlite3'), Path('/var/lib/verifin-sync-backups'))
