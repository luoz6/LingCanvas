package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.trade.OutboxInspection;
import com.lingcanvas.ai.trade.ReconciliationOrders;
import com.lingcanvas.ai.trade.ReconciliationReservations;
import com.lingcanvas.ai.trade.Trade;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class ReconciliationSources {
    enum Service { ORDER, PAY, CAMPAIGN, CREATION }

    private final RestClient client;
    private final OutboxInspection localOutbox;
    private final String order;
    private final String pay;
    private final String campaign;

    ReconciliationSources(OutboxInspection localOutbox,@Value("${AI_INTERNAL_KEY}") String key,
                          @Value("${AI_ORDER_URL:http://127.0.0.1:16102}") String order,
                          @Value("${AI_PAY_URL:http://127.0.0.1:16103}") String pay,
                          @Value("${AI_CAMPAIGN_URL:http://127.0.0.1:16101}") String campaign) {
        var transport=new SimpleClientHttpRequestFactory();
        transport.setConnectTimeout(1000);
        transport.setReadTimeout(3000);
        client=RestClient.builder().requestFactory(transport).defaultHeader(Trade.INTERNAL,key).build();
        this.localOutbox=localOutbox;
        this.order=order;
        this.pay=pay;
        this.campaign=campaign;
    }

    ReconciliationOrders.Page changes(Service source,LocalDateTime since,String afterNo,LocalDateTime until) {
        return required(client.get().uri(base(source)+"/changes?after={after}&afterNo={no}&until={until}",
                since.toString(),afterNo,until.toString()).retrieve().body(ReconciliationOrders.Page.class));
    }

    List<ReconciliationOrders.Fact> orders(Service source,List<String> ids) {
        if (ids.isEmpty()) return List.of();
        return required(client.post().uri(base(source)+"/lookup").body(new ReconciliationOrders.Lookup(ids))
                .retrieve().body(new ParameterizedTypeReference<List<ReconciliationOrders.Fact>>() {}));
    }

    List<ReconciliationReservations.Fact> reservations(List<String> reservationIds) {
        if (reservationIds == null || reservationIds.isEmpty()) return List.of();
        return required(client.post().uri(base(Service.CAMPAIGN)+"/reservations")
                .body(new ReconciliationReservations.Lookup(reservationIds))
                .retrieve().body(new ParameterizedTypeReference<List<ReconciliationReservations.Fact>>() {}));
    }

    OutboxInspection.Page outbox(Service source,LocalDateTime until,OutboxInspection.Cursor after) {
        if (source==Service.CREATION) return localOutbox.anomalies(until,after.state(),after.at(),after.eventId());
        return required(client.get().uri(base(source)+"/outbox-anomalies?asOf={until}&state={state}&after={at}&afterId={id}",
                until.toString(),after.state().name(),after.at().toString(),after.eventId())
                .retrieve().body(OutboxInspection.Page.class));
    }

    List<OutboxInspection.Event> events(Service source,List<String> ids) {
        var request=new OutboxInspection.Lookup(ids);
        if (source==Service.CREATION) return localOutbox.lookup(request);
        return required(client.post().uri(base(source)+"/outbox-lookup").body(request).retrieve()
                .body(new ParameterizedTypeReference<List<OutboxInspection.Event>>() {}));
    }

    private String base(Service source) {
        return switch (source) {
            case ORDER -> order;
            case PAY -> pay;
            case CAMPAIGN -> campaign;
            case CREATION -> throw new IllegalArgumentException("Creation facts are local");
        }+"/internal/reconciliation";
    }

    private static <T> T required(T result) {
        if (result==null) throw new org.springframework.web.client.RestClientException("Missing reconciliation response");
        return result;
    }
}
