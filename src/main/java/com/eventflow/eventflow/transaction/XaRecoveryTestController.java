
package com.eventflow.eventflow.transaction;

import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/test/xa-recovery")
public class XaRecoveryTestController {

    private final XaRecoveryTestService testService;

    public XaRecoveryTestController(XaRecoveryTestService testService) {
        this.testService = testService;
    }

    @PostMapping("/prepare")
    public Map<String, Object> prepareTestTransaction() throws Exception {

        long transactionId = testService.prepareTestTransaction();

        return Map.of(
                "message", "Both XA branches are PREPARED.",
                "transactionId", transactionId
        );
    }
}
