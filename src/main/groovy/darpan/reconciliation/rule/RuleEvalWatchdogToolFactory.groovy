package reconciliation.rule

import org.moqui.context.ToolFactory

/**
 * DAR-BE-414a (DAR-OPS-029 S02 F20). Ties the rule engine's halt timer to Moqui's life (MoquiConf.xml): destroy() shuts it
 * down, so an ECF re-init (tests, reload) leaves no watchdog thread holding the old component classloader.
 */
class RuleEvalWatchdogToolFactory implements ToolFactory<Void> {
    @Override
    Void getInstance(Object... parameters) { return null }

    @Override
    void destroy() { RuleEngineSupport.shutdownWatchdog() }
}
