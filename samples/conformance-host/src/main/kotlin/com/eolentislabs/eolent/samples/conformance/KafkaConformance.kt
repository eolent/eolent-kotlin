package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

private const val MAX_NAME = 100

/**
 * What the hub's Kafka categories (spec/kafka.md) need of the sample, with the profile `kafka`: a message of the type
 * `conformance.kafka.received` creates a widget named by its `data.marker`. A subscriber like any other, which saves its own
 * change and, delivery being at least once, detects its repeat.
 */
@Configuration(proxyBeanMethods = false)
class KafkaConformance {
    @Bean
    fun markerWidgetHandler(
        widgets: WidgetsController,
        unitOfWork: UnitOfWork,
    ): EventSubscriber =
        object : EventSubscriber {
            override val eventTypes = setOf("conformance.kafka.received")

            override fun handle(envelope: EventEnvelope) {
                val marker =
                    envelope.data
                        .get("marker")
                        ?.takeIf { it.isString }
                        ?.stringValue()
                if (marker.isNullOrEmpty() || marker.length > MAX_NAME) return
                unitOfWork.run { outbox -> if (!widgets.exists(marker)) widgets.add(outbox, marker) }
            }
        }
}
