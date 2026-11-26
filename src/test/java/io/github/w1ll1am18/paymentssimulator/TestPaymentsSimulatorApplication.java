package io.github.w1ll1am18.paymentssimulator;

import org.springframework.boot.SpringApplication;

public class TestPaymentsSimulatorApplication {

    public static void main(String[] args) {
        SpringApplication.from(PaymentsSimulatorApplication::main).with(TestcontainersConfiguration.class).run(args);
    }

}
