package com.lingcanvas.ai.creation;

import com.lingcanvas.ai.catalog.CatalogConfiguration;
import com.lingcanvas.ai.trade.TradeConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import({TradeConfiguration.class, CatalogConfiguration.class})
public class CreationApplication {
    public static void main(String[] args) {
        SpringApplication.run(CreationApplication.class, args);
    }
}
