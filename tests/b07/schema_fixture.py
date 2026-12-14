"""Execute Android's production DDL against local SQLite without an Android runtime."""
import ast
import pathlib
import re
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
JAVA = ROOT / "SaidIt/src/main/java/com/goodecho/app"


def java_strings(expression):
    return "".join(ast.literal_eval(s) for s in re.findall(r'"(?:[^"\\]|\\.)*"', expression))


def statements(section):
    return [java_strings(sql) for sql in re.findall(r"db.execSQL\((.*?)\);", section, re.S)]


def baseline(db):
    source = (JAVA / "EventIndex.java").read_text().split("void onCreate", 1)[1].split("void onUpgrade", 1)[0]
    for sql in statements(source):
        db.execute(sql)


def migrate(db):
    with tempfile.TemporaryDirectory() as work:
        work = pathlib.Path(work)
        sqlite = work / "SQLiteDatabase.java"
        sqlite.write_text("""
package android.database.sqlite;
public class SQLiteDatabase {
    public void execSQL(String sql) { System.out.println(sql); }
}
""")
        probe = work / "SchemaFixture.java"
        probe.write_text("""
package com.goodecho.app;
public class SchemaFixture {
    public static void main(String[] args) {
        OutboxSchema.install(new android.database.sqlite.SQLiteDatabase());
    }
}
""")
        sqlite.write_text(sqlite.read_text().replace("public void execSQL(String sql)", """
    public void execSQL(String sql, Object[] args) { throw new UnsupportedOperationException(); }
    public void execSQL(String sql)"""))
        subprocess.run(["javac", "-d", str(work), str(sqlite), str(probe), str(JAVA / "OutboxSchema.java")], check=True)
        for sql in subprocess.check_output(["java", "-cp", str(work), "com.goodecho.app.SchemaFixture"], text=True).splitlines():
            db.execute(sql)
