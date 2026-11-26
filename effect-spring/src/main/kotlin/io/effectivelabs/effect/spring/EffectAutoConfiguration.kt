package io.effectivelabs.effect.spring

import io.effectivelabs.effect.Clock
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.FailureReporter
import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.Interceptor
import io.effectivelabs.effect.Random
import io.micrometer.context.ContextSnapshotFactory
import org.slf4j.MDC
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.context.SecurityContextHolderStrategy
import org.springframework.transaction.PlatformTransactionManager

/**
 * Provides an [EffectRuntime] unless the application defines one.
 *
 * The runtime takes its [Clock], [Random] and [FiberExecutor] from the application's beans of those types, falling
 * back to the library defaults. Its executor is wrapped in a [ContextPropagatingFiberExecutor] that applies every
 * [FiberContextPropagator] bean. Every [Interceptor] bean wraps the effects marked with `named`, in bean order, and every
 * [FailureReporter] bean is told about failures nobody would otherwise see. The
 * runtime is closed with the application context, which interrupts its daemon fibers and waits for them.
 */
@AutoConfiguration(
    afterName = [
        "org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
    ],
)
public class EffectAutoConfiguration {
    /** The runtime built from the application's ports, propagators, interceptors and reporters. */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public fun effectRuntime(
        clock: ObjectProvider<Clock>,
        random: ObjectProvider<Random>,
        executor: ObjectProvider<FiberExecutor>,
        propagators: ObjectProvider<FiberContextPropagator>,
        interceptors: ObjectProvider<Interceptor>,
        reporters: ObjectProvider<FailureReporter>,
    ): EffectRuntime = EffectRuntime.create(
        clock.getIfAvailable(Clock::system),
        random.getIfAvailable(Random::system),
        ContextPropagatingFiberExecutor(
            executor.getIfAvailable(FiberExecutor::virtualThreads),
            propagators.orderedStream().toList(),
        ),
        interceptors.orderedStream().toList(),
        reporters.orderedStream().toList(),
    )

    /** Propagates the SLF4J MDC into forked fibers when SLF4J is on the classpath. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(MDC::class)
    public class MdcPropagation {
        /** The propagator for the SLF4J MDC. */
        @Bean
        @ConditionalOnMissingBean
        public fun mdcFiberContextPropagator(): MdcFiberContextPropagator = MdcFiberContextPropagator()
    }

    /** Propagates Micrometer context-propagation thread-locals into forked fibers when the library is on the classpath. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(ContextSnapshotFactory::class)
    public class MicrometerPropagation {
        /** The propagator for Micrometer context propagation. */
        @Bean
        @ConditionalOnMissingBean
        public fun micrometerFiberContextPropagator(snapshots: ObjectProvider<ContextSnapshotFactory>): MicrometerFiberContextPropagator =
            MicrometerFiberContextPropagator(snapshots.getIfAvailable { ContextSnapshotFactory.builder().build() })
    }

    /** Propagates the Spring Security context into forked fibers when Spring Security is on the classpath. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(SecurityContextHolder::class)
    public class SecurityContextPropagation {
        /** The propagator for the Spring Security context. */
        @Bean
        @ConditionalOnMissingBean
        public fun securityContextFiberContextPropagator(
            holder: ObjectProvider<SecurityContextHolderStrategy>,
        ): SecurityContextFiberContextPropagator =
            SecurityContextFiberContextPropagator(holder.getIfAvailable(SecurityContextHolder::getContextHolderStrategy))
    }

    /** Provides [EffectTransactions] when the application has a single [PlatformTransactionManager]. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(PlatformTransactionManager::class)
    public class Transactions {
        /** The transaction operator on the application's transaction manager. */
        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnSingleCandidate(PlatformTransactionManager::class)
        public fun effectTransactions(transactionManager: PlatformTransactionManager): EffectTransactions =
            EffectTransactions(transactionManager)
    }
}
