package darpan.common

import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals

/** DRP-177: size limits come from a system property, and fall back to the default when unset or not a number. */
class ServerSettingTests {
    private static final String KEY = "darpan.jsonschema.maxSchemaTextBytes"
    private static final long DEFAULT = 5L * 1024L * 1024L

    @Test
    void aSystemPropertyChangesTheSchemaLimit() {
        String before = System.getProperty(KEY)
        try {
            System.clearProperty(KEY)
            assertEquals(DEFAULT, ServerSetting.longValue(KEY, DEFAULT))
            System.setProperty(KEY, " 1024 ")
            assertEquals(1024L, ServerSetting.longValue(KEY, DEFAULT))
            System.setProperty(KEY, "lots")
            assertEquals(DEFAULT, ServerSetting.longValue(KEY, DEFAULT))
        } finally {
            if (before == null) System.clearProperty(KEY) else System.setProperty(KEY, before)
        }
    }
}
