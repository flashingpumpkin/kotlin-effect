package shop

import java.util.UUID

fun interface OrderIds {
    fun next(): OrderId
}

class RandomOrderIds : OrderIds {
    override fun next(): OrderId = OrderId("ord_${UUID.randomUUID().toString().replace("-", "")}")
}
