package darpan.common

import org.moqui.Moqui
import org.moqui.impl.context.ExecutionContextFactoryImpl

/**
 * For code that holds no ec and must read through one (a pooled thread, a Spark builder, an automation window): the
 * thread's ec when a Moqui factory runs, and null when none does (Moqui.getExecutionContext throws without a factory).
 * An ec made here is destroyed afterwards. So a pooled thread never keeps one, or the user and access scope it would
 * carry into its next task (DAR-BE-417 R5). DarpanSettings and PeakReadPolicy follow the same pattern.
 */
final class ThreadExecutionContexts {
    private ThreadExecutionContexts() {}

    static <T> T withThreadExecutionContext(Closure<T> work) {
        def factory
        try {
            factory = Moqui.getExecutionContextFactory()
        } catch (Throwable ignored) {
            factory = null
        }
        if (!(factory instanceof ExecutionContextFactoryImpl)) return work.call(null)
        ExecutionContextFactoryImpl ecfi = (ExecutionContextFactoryImpl) factory
        boolean created = ecfi.activeContext.get() == null
        def context = ecfi.getExecutionContext()
        try {
            return work.call(context)
        } finally {
            if (created) ecfi.destroyActiveExecutionContext()
        }
    }
}
