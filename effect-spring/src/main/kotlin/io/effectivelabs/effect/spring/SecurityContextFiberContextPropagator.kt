package io.effectivelabs.effect.spring

import org.springframework.security.core.context.SecurityContext
import org.springframework.security.core.context.SecurityContextHolderStrategy

/** Propagates the Spring Security context of the forking thread into forked fibers. */
public class SecurityContextFiberContextPropagator(
    private val holder: SecurityContextHolderStrategy,
) : FiberContextPropagator {
    /** Captures the Spring Security context of the calling thread. */
    override fun capture(): FiberContextSnapshot {
        val captured = holder.context
        return FiberContextSnapshot { fiber ->
            Runnable {
                val previous = holder.context
                holder.context = captured
                try {
                    fiber.run()
                } finally {
                    restore(previous)
                }
            }
        }
    }

    private fun restore(previous: SecurityContext) {
        if (previous == holder.createEmptyContext()) holder.clearContext() else holder.context = previous
    }
}
