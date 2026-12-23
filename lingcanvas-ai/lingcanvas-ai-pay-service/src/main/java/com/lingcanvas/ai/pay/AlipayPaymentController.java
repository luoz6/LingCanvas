package com.lingcanvas.ai.pay;

import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.lingcanvas.ai.trade.Trade.Payment;
import static com.lingcanvas.ai.trade.Trade.PaymentChannels;

@RestController
class AlipayPaymentController {
    private final AlipayPaymentService alipay;

    AlipayPaymentController(AlipayPaymentService alipay) {
        this.alipay = alipay;
    }

    @GetMapping("/internal/payments/channels")
    PaymentChannels channels() {
        return alipay.channels();
    }

    @PostMapping("/internal/payments/{no}/sync")
    Payment sync(@PathVariable("no") String no) {
        return alipay.syncOrder(no);
    }

    @PostMapping(value = "/api/payments/alipay/notify", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE, produces = MediaType.TEXT_PLAIN_VALUE)
    String notifyCallback(@RequestParam Map<String, String> params) {
        return alipay.handleAsyncNotify(params) ? "success" : "failure";
    }
}
