package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.BoundFilters
import com.eolentislabs.eolent.data.BoundTenant
import com.eolentislabs.eolent.data.BoundTenantEntity
import com.eolentislabs.eolent.data.ImportedIdentifier
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.Filter
import org.hibernate.annotations.Generated
import org.hibernate.generator.EventType
import java.util.UUID

/** A row of another application's table: its own key, the identifier the database gives, the version the database keeps. */
@Entity
@Table(name = "contract_item")
@BoundTenant("shop")
@Filter(name = BoundFilters.TENANT, condition = "'shop' in (:modules)")
open class ContractItem(
    @field:Column(nullable = false, length = 100) open var name: String = "",
) : BoundTenantEntity() {
    @field:Id
    @field:GeneratedValue(strategy = GenerationType.IDENTITY)
    @field:Column(name = "item_id")
    open var key: Int? = null

    @field:ImportedIdentifier
    @field:Generated(event = [EventType.INSERT])
    @field:Column(name = "eolent_id", insertable = false, updatable = false)
    open var id: UUID? = null

    @field:Generated(event = [EventType.INSERT, EventType.UPDATE])
    @field:Column(name = "xmin", insertable = false, updatable = false)
    open var rowVersion: String? = null
}

/** A part of the record in a second table with the same key. */
@Entity
@Table(name = "contract_item_stock")
@BoundTenant("shop")
@Filter(name = BoundFilters.TENANT, condition = "'shop' in (:modules)")
open class ContractItemStock(
    @field:Id @field:Column(name = "item_id") open var key: Int = 0,
    @field:Column(nullable = false) open var amount: Int = 0,
) : BoundTenantEntity() {
    @field:Generated(event = [EventType.INSERT, EventType.UPDATE])
    @field:Column(name = "xmin", insertable = false, updatable = false)
    open var rowVersion: String? = null
}
