package com.eolentislabs.eolent.kernel.manifest

/** The conversions of a module name (lowercase segments with dots and hyphens) that the hub's naming rules use. */
public object ModuleNaming {
    /**
     * PascalCase (ADR 0004): each dot-separated segment keeps its place, and within it hyphens are removed and the next
     * letter is capitalised. `user-admin` is `UserAdmin`, `billing.invoices` is `Billing.Invoices`.
     */
    public fun pascal(module: String): String =
        module.split('.').joinToString(".") { segment ->
            segment.split('-').filter { it.isNotEmpty() }.joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
        }

    /**
     * camelCase (`spec/api-conventions.md` section 1): dots and hyphens are removed, each following letter is capitalised
     * and the first is lowercase. `billing.invoices` is `billingInvoices`. Not injective: `user-admin` and `user.admin`
     * give the same prefix, so two such modules cannot be installed together.
     */
    public fun camel(module: String): String =
        module
            .split('.', '-')
            .filter { it.isNotEmpty() }
            .mapIndexed { index, part -> if (index == 0) part else part.replaceFirstChar(Char::uppercaseChar) }
            .joinToString("")
}
