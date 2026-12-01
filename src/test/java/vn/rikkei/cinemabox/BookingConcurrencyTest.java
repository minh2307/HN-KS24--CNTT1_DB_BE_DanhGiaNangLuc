package vn.rikkei.cinemabox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class BookingConcurrencyTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void concurrentBookingsOnSingleShowtimePreventOversellAndNeverFalselyReject() throws Exception {
        // Suất 7 có 8 ghế trống, giá 90.000; 24 luồng cùng đặt 1 vé -> đúng 8 vé thành công, 16 bị 409.
        int threadCount = 24;
        List<Callable<ResponseEntity<String>>> tasks = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            tasks.add(() -> restTemplate.postForEntity(
                    "/api/bookings",
                    Map.of("customerId", 2, "showtimeId", 7, "quantity", 1),
                    String.class));
        }

        List<ResponseEntity<String>> responses = runConcurrently(tasks);

        int created = 0;
        int notEnoughSeats = 0;
        for (ResponseEntity<String> res : responses) {
            JsonNode json = objectMapper.readTree(res.getBody());
            int status = res.getStatusCode().value();
            if (status == 201) {
                created++;
                assertEquals("CONFIRMED", json.get("status").asText());
                assertFalse(json.get("paymentRef").asText().isBlank());
            } else if (status == 409) {
                notEnoughSeats++;
                assertEquals("NOT_ENOUGH_SEATS", json.get("error").asText());
            } else {
                throw new AssertionError("Unexpected status " + status + ": " + res.getBody());
            }
        }

        assertEquals(8, created);
        assertEquals(16, notEnoughSeats);

        Integer remainingSeats = jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 7", Integer.class);
        Integer confirmedNewTickets = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM bookings WHERE showtime_id = 7 AND id > 15 AND status = 'CONFIRMED'",
                Integer.class);
        assertEquals(0, remainingSeats);
        assertEquals(8, confirmedNewTickets);
    }

    @Test
    void concurrentBookingsAcrossTwoShowtimesRemainConsistent() throws Exception {
        // Suất 7 có 8 ghế, suất 13 có 19 ghế; bắn đồng thời vào cả hai suất.
        List<Callable<Map.Entry<Long, ResponseEntity<String>>>> tasks = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            tasks.add(() -> Map.entry(7L, restTemplate.postForEntity(
                    "/api/bookings",
                    Map.of("customerId", 2, "showtimeId", 7, "quantity", 1),
                    String.class)));
        }
        for (int i = 0; i < 25; i++) {
            tasks.add(() -> Map.entry(13L, restTemplate.postForEntity(
                    "/api/bookings",
                    Map.of("customerId", 2, "showtimeId", 13, "quantity", 1),
                    String.class)));
        }

        List<Map.Entry<Long, ResponseEntity<String>>> responses = runConcurrently(tasks);

        int ok7 = 0;
        int full7 = 0;
        int ok13 = 0;
        int full13 = 0;
        for (var entry : responses) {
            int status = entry.getValue().getStatusCode().value();
            if (entry.getKey() == 7L) {
                if (status == 201) ok7++;
                else if (status == 409) full7++;
                else throw new AssertionError("Unexpected status for showtime 7: " + status);
            } else {
                if (status == 201) ok13++;
                else if (status == 409) full13++;
                else throw new AssertionError("Unexpected status for showtime 13: " + status);
            }
        }

        assertEquals(8, ok7);
        assertEquals(7, full7);
        assertEquals(19, ok13);
        assertEquals(6, full13);
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 7", Integer.class));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 13", Integer.class));
    }

    @Test
    void concurrentBookingsMixedWithPaymentFailuresMaintainExactSeatsAndStatusCodes() throws Exception {
        // Đặt suất 14 (giá 250.000) về 8 ghế:
        // - 4 request quantity=4 (1.000.000 -> thanh toán hợp lệ, tối đa 2 request thành công).
        // - 6 request quantity=5 (1.250.000 -> thanh toán bị từ chối 402, hoặc 409 nếu ghế đã bán hết).
        jdbcTemplate.update("UPDATE showtimes SET available_seats = 8 WHERE id = 14");

        List<Callable<Map.Entry<Integer, ResponseEntity<String>>>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> Map.entry(4, restTemplate.postForEntity(
                    "/api/bookings",
                    Map.of("customerId", 2, "showtimeId", 14, "quantity", 4),
                    String.class)));
        }
        for (int i = 0; i < 6; i++) {
            tasks.add(() -> Map.entry(5, restTemplate.postForEntity(
                    "/api/bookings",
                    Map.of("customerId", 2, "showtimeId", 14, "quantity", 5),
                    String.class)));
        }

        List<Map.Entry<Integer, ResponseEntity<String>>> responses = runConcurrently(tasks);

        int validCreated = 0;
        int validNotEnoughSeats = 0;
        int failedPayment = 0;
        int failedNotEnoughSeats = 0;

        for (var entry : responses) {
            int qty = entry.getKey();
            int status = entry.getValue().getStatusCode().value();
            JsonNode json = objectMapper.readTree(entry.getValue().getBody());
            if (qty == 4) {
                if (status == 201) {
                    validCreated++;
                    assertEquals("CONFIRMED", json.get("status").asText());
                    assertNotNull(json.get("paymentRef").asText());
                } else if (status == 409) {
                    validNotEnoughSeats++;
                    assertEquals("NOT_ENOUGH_SEATS", json.get("error").asText());
                } else {
                    throw new AssertionError("Unexpected status for qty=4: " + status + " " + entry.getValue().getBody());
                }
            } else {
                if (status == 402) {
                    failedPayment++;
                    assertEquals("PAYMENT_FAILED", json.get("error").asText());
                } else if (status == 409) {
                    failedNotEnoughSeats++;
                    assertEquals("NOT_ENOUGH_SEATS", json.get("error").asText());
                } else {
                    throw new AssertionError("Unexpected status for qty=5: " + status + " " + entry.getValue().getBody());
                }
            }
        }

        assertEquals(2, validCreated);
        assertEquals(2, validNotEnoughSeats);
        assertEquals(6, failedPayment + failedNotEnoughSeats);

        Integer remainingSeats = jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 14", Integer.class);
        Integer soldSeats = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(quantity), 0) FROM bookings WHERE showtime_id = 14 AND status = 'CONFIRMED'",
                Integer.class);
        Integer missingPaymentRef = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE showtime_id = 14 AND status = 'CONFIRMED' AND (payment_ref IS NULL OR payment_ref = '')",
                Integer.class);

        assertEquals(0, remainingSeats);
        assertEquals(8, soldSeats);
        assertEquals(0, missingPaymentRef);
    }

    @Test
    void concurrentCancelRequestsOnlyRestoreSeatsOnce() throws Exception {
        int threadCount = 10;
        List<Callable<ResponseEntity<String>>> tasks = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            tasks.add(() -> restTemplate.postForEntity("/api/bookings/1/cancel", null, String.class));
        }

        List<ResponseEntity<String>> responses = runConcurrently(tasks);

        int ok = 0;
        int invalidState = 0;
        for (ResponseEntity<String> res : responses) {
            JsonNode json = objectMapper.readTree(res.getBody());
            int status = res.getStatusCode().value();
            if (status == 200) {
                ok++;
                assertEquals("CANCELLED", json.get("status").asText());
            } else if (status == 409) {
                invalidState++;
                assertEquals("INVALID_STATE", json.get("error").asText());
            } else {
                throw new AssertionError("Unexpected status " + status + ": " + res.getBody());
            }
        }

        assertEquals(1, ok);
        assertEquals(9, invalidState);
        assertEquals(37, jdbcTemplate.queryForObject(
                "SELECT available_seats FROM showtimes WHERE id = 1", Integer.class));
        assertTrue(ok == 1);
    }

    private <T> List<T> runConcurrently(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>(tasks.size());
        try {
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            ready.await();
            start.countDown();

            List<T> results = new ArrayList<>(tasks.size());
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
