package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.trade.Trade.OrderSummary;
import com.lingcanvas.ai.trade.Trade.OrderView;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.USER;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@Component
class CampaignOrders {
    private final RestClient order;

    CampaignOrders(RestClient client, @Value("${AI_ORDER_URL:http://127.0.0.1:16102}") String url) {
        this.order=client.mutate().baseUrl(url).build();
    }

    OrderView lookup(String purchase, long user) {
        var result=order.get().uri("/internal/orders/purchase/{no}",purchase)
                .header(USER,Long.toString(user)).retrieve().toEntity(OrderView.class);
        if (result.getStatusCode().value()==204) return null;
        if (result.getStatusCode().value()==200 && result.getBody()!=null) return result.getBody();
        throw new ResponseStatusException(SERVICE_UNAVAILABLE,"ORDER_STATUS_UNAVAILABLE");
    }

    private record PurchasePresence(Boolean hasOrder) {}

    boolean hasOrderForAnyPurchase(List<String> numbers) {
        var result=order.post().uri("/internal/reconciliation/purchases").body(Map.of("purchaseNos",numbers))
                .retrieve().toEntity(PurchasePresence.class);
        if (result.getStatusCode().value()!=200 || result.getBody()==null || result.getBody().hasOrder()==null) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE,"ORDER_STATUS_UNAVAILABLE");
        }
        return result.getBody().hasOrder();
    }

    record BatchOrders(Map<String, OrderView> orders) {}

    BatchOrders lookupBatch(List<String> purchaseNos) {
        if (purchaseNos == null || purchaseNos.isEmpty()) return new BatchOrders(Map.of());
        var result = order.post().uri("/internal/orders/batch-lookup")
                .body(Map.of("purchaseNos", purchaseNos)).retrieve()
                .toEntity(new ParameterizedTypeReference<Map<String, OrderView>>() {});
        if (result.getStatusCode().value() != 200 || result.getBody() == null) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE");
        }
        return new BatchOrders(result.getBody());
    }

    Map<String, OrderSummary> lookupPage(List<String> purchaseNos, long user) {
        var result = order.post().uri("/internal/orders/by-purchases").header(USER, Long.toString(user))
                .body(Map.of("purchaseNos", purchaseNos)).retrieve()
                .toEntity(new ParameterizedTypeReference<Map<String, OrderSummary>>() {});
        if (result.getStatusCode().value() != 200 || result.getBody() == null
                || !purchaseNos.containsAll(result.getBody().keySet())
                || result.getBody().values().stream().anyMatch(view ->
                        view == null || view.orderNo() == null || view.orderStatus() == null
                                || view.fulfillmentStatus() == null)) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE");
        }
        return result.getBody();
    }
}
