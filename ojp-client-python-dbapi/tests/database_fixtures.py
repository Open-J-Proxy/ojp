import csv
from functools import wraps
from pathlib import Path


DATABASES = {"h2", "postgres", "mysql", "mariadb", "oracle", "sqlserver", "db2", "cockroachdb"}


def load_connections(path):
    with Path(path).open(newline="", encoding="utf-8") as fixture:
        cases = list(csv.reader(fixture, strict=True))
    if not cases or any(
        len(row) != 4 or row[0] not in DATABASES or not row[1].strip()
        for row in cases
    ):
        raise ValueError("database CSV must contain database,URL,user,password rows without a header")
    return cases


def for_each_connection(test):
    @wraps(test)
    def run(self):
        for index, case in enumerate(self.cases):
            with self.subTest(case=index + 1, database=case[0]):
                self.database, self.url, self.user, self.password = case
                test(self)
    return run
