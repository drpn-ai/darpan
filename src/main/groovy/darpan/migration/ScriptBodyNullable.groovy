package darpan.migration

/**
 * DAR-BE-466 (Aditi 2026-12-10). A saved script's text lives in its file (moqui-jexl ScriptBodyStore), so
 * UserScript.scriptBody is empty for every script saved from now on and is no longer not-null (NullableColumn). Until this
 * runs on a database made before, saving an insight fails; rows already saved keep their text and still run.
 */
class ScriptBodyNullable {

    static final String ENTITY = "jexl.script.UserScript"
    static final String FIELD = "scriptBody"

    /** The registered migration: [changed, statement, message, error]. */
    static Map run(def ec, boolean dryRun) {
        return NullableColumn.allowNull(ec, ENTITY, FIELD, dryRun)
    }
}
