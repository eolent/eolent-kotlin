package com.eolentislabs.eolent.samples.bookings

import com.eolentislabs.eolent.http.EolentHttpClients
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import jakarta.persistence.EntityManager
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/** The beans of the example. The module's manifest is `META-INF/eolent/modules/bookings/module.json`. */
@Configuration(proxyBeanMethods = false)
open class BookingsConfiguration {
    @Bean
    open fun bookingStore(em: EntityManager): BookingStore = JpaBookingStore(em)

    @Bean
    open fun bookingChanges(audit: AuditTrail) = BookingChanges(audit)

    @Bean
    open fun bookingAnswers(
        unitOfWork: UnitOfWork,
        store: BookingStore,
        changes: BookingChanges,
    ) = BookingAnswers(unitOfWork, store, changes)

    @Bean
    open fun supplier(
        clients: EolentHttpClients,
        @Value($$"${bookings.supplier.base-url:https://supplier.example.com}") baseUrl: String,
    ): Supplier = SupplierClient(clients, baseUrl)

    @Bean
    open fun confirmBooking(
        unitOfWork: UnitOfWork,
        store: BookingStore,
        changes: BookingChanges,
        answers: BookingAnswers,
        supplier: Supplier,
        clock: Clock,
    ) = ConfirmBooking(unitOfWork, store, changes, answers, supplier, clock)

    // docs: begin registration
    @Bean
    open fun settleBookings(
        unitOfWork: UnitOfWork,
        store: BookingStore,
        answers: BookingAnswers,
        supplier: Supplier,
        clock: Clock,
    ) = JobRegistration("Bookings.Jobs.Settle", SettleBookings(unitOfWork, store, answers, supplier, clock))
    // docs: end registration
}
