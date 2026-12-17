package com.lingcanvas.ai.order;

import org.springframework.web.bind.annotation.*;

import static com.lingcanvas.ai.trade.Trade.USER;
import static org.springframework.http.HttpStatus.ACCEPTED;

@RestController
class OrderCancellation {
    private final OrderExpiry expiry;

    OrderCancellation(OrderExpiry expiry) {
        this.expiry=expiry;
    }

    @PostMapping("/api/orders/{orderNo}/cancel")
    @ResponseStatus(ACCEPTED)
    void cancel(@RequestHeader(USER) long user,@PathVariable("orderNo") String orderNo) {
        expiry.cancel(orderNo,user);
    }
}
