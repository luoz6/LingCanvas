package com.lingcanvas.ai.campaign;

import com.lingcanvas.ai.trade.Trade.BatchOrderItem;
import com.lingcanvas.ai.trade.Trade.OrderSummary;
import com.lingcanvas.ai.trade.Trade.OrderView;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import static com.lingcanvas.ai.trade.Trade.USER;
import static com.lingcanvas.ai.trade.Trade.id;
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

    record BatchOrdersV2(Map<String, BatchOrderItem> items) {}

    static final class BatchLookupV2UnsupportedException extends RuntimeException {
        BatchLookupV2UnsupportedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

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

    BatchOrdersV2 lookupBatchV2(List<String> purchaseNos) {
        if (purchaseNos == null || purchaseNos.isEmpty()) return new BatchOrdersV2(Map.of());
        var expected = new LinkedHashSet<String>(purchaseNos.size() * 2);
        for (String purchaseNo : purchaseNos) {
            id(purchaseNo);
            expected.add(purchaseNo);
        }
        org.springframework.http.ResponseEntity<List<BatchOrderItem>> result;
        try {
            result = order.post().uri("/internal/orders/batch-lookup-v2")
                    .body(Map.of("purchaseNos", List.copyOf(expected))).retrieve()
                    .toEntity(new ParameterizedTypeReference<List<BatchOrderItem>>() {});
        } catch (HttpClientErrorException error) {
            int code = error.getStatusCode().value();
            if (code == 404 || code == 405) {
                throw new BatchLookupV2UnsupportedException("Order service does not support batch-lookup-v2 (" + code + ")", error);
            }
            throw error;
        } catch (HttpServerErrorException error) {
            if (error.getStatusCode().value() == 501) {
                throw new BatchLookupV2UnsupportedException("Order service does not support batch-lookup-v2 (501)", error);
            }
            throw error;
        }
        if (result.getStatusCode().value() != 200 || result.getBody() == null) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE");
        }
        return new BatchOrdersV2(validateBatchItems(expected, result.getBody()));
    }

    private static Map<String, BatchOrderItem> validateBatchItems(Set<String> expected, List<BatchOrderItem> body) {
        Map<String, BatchOrderItem> items = new LinkedHashMap<>(expected.size() * 2);
        for (BatchOrderItem item : body) {
            if (item == null || item.purchaseNo() == null || !expected.contains(item.purchaseNo())) {
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE");
            }
            if (items.put(item.purchaseNo(), item) != null) {
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE");
            }
            if (BatchOrderItem.NOT_FOUND.equals(item.result())) {
                if (item.userId() != null || item.order() != null) {
                    throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE");
                }
            } else if (BatchOrderItem.FOUND.equals(item.result())) {
                validateFoundItem(item);
            } else {
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE");
            }
        }
        if (items.size() != expected.size()) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE");
        }
        return items;
    }

    private static void validateFoundItem(BatchOrderItem item) {
        try {
            id(item.userId());
            OrderView view = item.order();
            if (view == null) throw new IllegalArgumentException("Missing order view");
            id(view.orderNo());
            if (view.reservationId() != null) id(view.reservationId());
            if (view.amountFen() <= 0 || view.credits() <= 0) {
                throw new IllegalArgumentException("Invalid amount or credits");
            }
            if (view.fulfillmentStatus() == null || view.fulfillmentStatus().isBlank()) {
                throw new IllegalArgumentException("Missing fulfillment status");
            }
            if (view.orderStatus() == null) throw new IllegalArgumentException("Missing order status");
            switch (view.orderStatus()) {
                case "PENDING_PAYMENT", "CLOSING", "PAID", "CLOSED" -> {}
                default -> throw new IllegalArgumentException("Unknown order status");
            }
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "ORDER_STATUS_UNAVAILABLE", invalid);
        }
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
