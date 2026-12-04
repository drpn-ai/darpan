package darpan.common

/** A server setting read the way production sets it: an environment variable, else a system property (see AgentSwitch). */
class ServerSetting {
    /** The setting's long value, or defaultValue when unset or not a number. The environment name is the property upper-cased, dots as underscores. */
    static long longValue(String property, long defaultValue) {
        String configured = System.getenv(property.toUpperCase().replace('.', '_'))?.toString()?.trim() ?:
                System.getProperty(property)?.toString()?.trim()
        return configured && configured.isLong() ? Long.parseLong(configured) : defaultValue
    }
}
