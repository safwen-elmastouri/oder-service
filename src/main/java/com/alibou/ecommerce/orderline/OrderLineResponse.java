package com.alibou.ecommerce.orderline;

public record OrderLineResponse(
        Integer id,
        Integer productId,
        double quantity
) { }
