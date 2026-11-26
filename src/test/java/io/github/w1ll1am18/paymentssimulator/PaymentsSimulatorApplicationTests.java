package io.github.w1ll1am18.paymentssimulator;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
class PaymentsSimulatorApplicationTests {

    @Test
    void contextLoads() {
    }

}
