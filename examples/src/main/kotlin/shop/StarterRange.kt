package shop

enum class StarterRange(val sku: Sku, val unitPrice: Money, val stock: Quantity) {
    Tea(Sku("tea"), Money(450), Quantity(100)),
    Coffee(Sku("coffee"), Money(900), Quantity(50)),
    Teapot(Sku("teapot"), Money(3_500), Quantity(5));

    companion object {
        val fraudCeiling = Money(100_000)
        val blockedCustomer = CustomerId("cus_mallory")

        fun prices(): Map<Sku, Money> = entries.associate { it.sku to it.unitPrice }

        fun stock(): Map<Sku, Quantity> = entries.associate { it.sku to it.stock }
    }
}
