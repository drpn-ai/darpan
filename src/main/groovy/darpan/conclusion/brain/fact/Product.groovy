package darpan.conclusion.brain.fact

import groovy.transform.CompileStatic
import groovy.transform.EqualsAndHashCode
import groovy.transform.ToString

/**
 * DAR-BE-186. An OMS product, one per product id in a world: its SKU as the item read gave it and, once the
 * productNetsuiteId question is answered, its NETSUITE_PRODUCT_ID (null: HotWax has none for it).
 */
@CompileStatic
@EqualsAndHashCode(includes = ["productId"])
@ToString(includes = ["productId", "sku"], includePackage = false)
class Product {
    String productId
    String sku
    String netsuiteProductId

    /**
     * DAR-BE-464. Facts that each hold a product (ProductNotInNetsuite), in SKU order, then product id, so a cause naming
     * several reads the same whatever order the lines came in. Dynamic: the facts are types the pack declares.
     */
    @groovy.transform.CompileDynamic
    static List bySku(Collection facts) {
        return (facts ?: []).sort(false) { Object a, Object b ->
            Product x = a.product as Product, y = b.product as Product
            (x?.sku ?: "") <=> (y?.sku ?: "") ?: (x?.productId ?: "") <=> (y?.productId ?: "")
        }
    }
}
