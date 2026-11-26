package io.effectivelabs.effect.spring

import org.slf4j.MDC

/** Propagates the SLF4J [MDC] of the forking thread into forked fibers. */
public class MdcFiberContextPropagator : FiberContextPropagator {
    /** Captures the SLF4J MDC of the calling thread. */
    override fun capture(): FiberContextSnapshot {
        val captured = currentMdc()
        return FiberContextSnapshot { fiber ->
            Runnable {
                val previous = currentMdc()
                MDC.setContextMap(captured)
                try {
                    fiber.run()
                } finally {
                    MDC.setContextMap(previous)
                }
            }
        }
    }

    private fun currentMdc(): Map<String, String> = MDC.getCopyOfContextMap().orEmpty()
}
