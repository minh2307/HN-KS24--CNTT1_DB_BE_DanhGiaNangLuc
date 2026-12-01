# Bài làm CinemaBox – Database + Backend

Họ tên: Nguyễn Sơn Minh
Mã sinh viên: B24DTCN431
Lớp: CNTT1

## Pha 1 (không dùng AI)

Tự đánh dấu phần đã xong trước mốc 1 (chỉ để GV tham khảo, không thay cho kết quả chấm):

- [X] I1  - [X] I2  - [X] I3  - [X] Endpoint GET /api/bookings/{id}
- [X] F1  - [X] F2  - [X] F3  - [X] API khách hàng (tạo, xem, danh sách, validate, lỗi)

Ghi chú (nếu có):

## Pha 2 (được dùng AI)

### Cách bạn chống bán vượt số ghế khi nhiều người đặt cùng lúc

- **Giải pháp đã chọn:** Kết hợp **per-showtime lock ở tầng Service** (`ShowtimeLockManager`) bọc bên ngoài ranh giới **`@Transactional`** (`BookingTransactionService`), cùng lớp bảo vệ cuối ở CSDL **`CONSTRAINT ck_showtimes_available_seats CHECK (available_seats >= 0)`** trong `schema.sql`.
- **Vì sao chọn cách này:**
  1. **Song song giữa các suất khác nhau, tuần tự trên cùng một suất:** Mỗi `showtimeId` dùng một `ReentrantLock` riêng nên các yêu cầu đặt/huỷ vào cùng suất chiếu được tuần tự hoá xuyên suốt từ lúc đọc/trừ ghế, gọi `PaymentGateway.charge(...)` (~80 ms) cho tới khi transaction commit/rollback; trong khi đó các suất chiếu khác nhau vẫn chạy song song.
  2. **Không phụ thuộc `LOCK_TIMEOUT` của H2 và tránh chiếm dụng connection pool:** Luồng đang chờ khoá dừng ở JVM (`ReentrantLock`) trước khi mở `@Transactional`, nên không giữ kết nối Hikari và không gây lỗi `LOCK_TIMEOUT=10000` của H2 khi nhiều request xếp hàng.
  3. **Tránh sai ranh giới transaction (lost update) và tránh từ chối nhầm `409`:** `BookingService` (không gắn `@Transactional`) giữ lock bên ngoài `BookingTransactionService` (`@Transactional`). Nhờ vậy, giao dịch trước chắc chắn đã commit hoặc rollback xong trước khi luồng sau đọc `available_seats`, không xảy ra đọc dữ liệu chưa commit hoặc báo `409 NOT_ENOUGH_SEATS` nhầm trong lúc luồng trước sắp lỗi thanh toán.
  4. **Quản lý vòng đời lock an toàn, không rò rỉ bộ nhớ:** `ShowtimeLockManager` dùng `ConcurrentHashMap<Long, LockEntry>` với bộ đếm `activeCount` thao tác nguyên tử trong `compute` và `computeIfPresent`; entry chỉ bị xoá khi `activeCount == 0`, vừa tránh race condition khi xoá lock đang có luồng chờ, vừa không rò rỉ bộ nhớ.
  5. **Phòng thủ chiều sâu ở DB:** Ràng buộc `CHECK (available_seats >= 0)` trong `schema.sql` đảm bảo CSDL không bao giờ lưu số ghế âm kể cả khi có thao tác SQL trực tiếp.
- **Kiểm chứng:** Đã kiểm chứng qua `ShowtimeLockManagerTest` (loại trừ lẫn nhau cùng suất, song song khác suất, `activeLockCount() == 0` sau khi chạy xong/lỗi), `BookingConcurrencyTest` (24 luồng cùng 1 suất, 40 luồng trên 2 suất song song, kịch bản đồng thời lẫn request thanh toán lỗi, và 10 luồng huỷ vé đồng thời) và `BookingPhase2ApiTest` (kiểm thử constraint `CHECK` trực tiếp bằng `JdbcTemplate`).

### Cách bạn hoàn tác khi thanh toán lỗi

- Trong `BookingTransactionService.createInTransaction(...)` (được đánh dấu `@Transactional`):
  1. Kiểm tra tồn tại `Customer` và `Showtime` (thiếu thì ném `ResourceNotFoundException` → `404 NOT_FOUND`).
  2. Kiểm tra đủ ghế (`availableSeats >= quantity`, thiếu thì ném `NotEnoughSeatsException` → `409 NOT_ENOUGH_SEATS` trước khi gọi cổng thanh toán).
  3. Tính `totalAmount = price * quantity`; nếu `memberLevel` là `GOLD` thì giảm 15% làm tròn xuống tới đồng: `(subtotal * 85L) / 100L`.
  4. Trừ `available_seats` của `Showtime` và `saveAndFlush` trong DB, sau đó mới gọi `paymentGateway.charge(customerId, totalAmount)`.
  5. Nếu `PaymentGateway.charge(...)` ném `PaymentFailedException` (là `RuntimeException`), không bắt nuốt ngoại lệ trong service nên Spring `@Transactional` tự động **rollback toàn bộ giao dịch** (khôi phục `available_seats` về nguyên trạng và không lưu bất kỳ bản ghi `Booking` `CONFIRMED` nào).
  6. `GlobalExceptionHandler` chuyển `PaymentFailedException` thành HTTP `402 PAYMENT_FAILED` theo đúng cấu trúc `ApiError`.

### Giải thích hoạt động các chức năng đã triển khai ở Pha 2

- **`POST /api/bookings` (`BookingController.create` → `BookingService.create` → `BookingTransactionService.createInTransaction`):**
  - Validate `CreateBookingRequest` bằng Bean Validation (`@NotNull` cho `customerId`, `showtimeId`, `quantity`; `@Min(1) @Max(8)` cho `quantity`), sai trả `400 VALIDATION_FAILED` kèm `details`.
  - Giữ lock theo `showtimeId`, kiểm tra dữ liệu, tính tiền (giảm 15% cho `GOLD`), trừ ghế, gọi thanh toán và lưu vé `CONFIRMED` kèm `paymentRef`, `createdAt`, trả về `201 Created` với `BookingResponse` (8 trường).
- **`POST /api/bookings/{id}/cancel` (`BookingController.cancel` → `BookingService.cancel` → `BookingTransactionService.cancelInTransaction`):**
  - Tra `showtimeId` của vé trước (`404 NOT_FOUND` nếu vé không tồn tại), sau đó giữ per-showtime lock trên `showtimeId` để đồng bộ với luồng đặt vé và tránh huỷ trùng đồng thời.
  - Kiểm tra vé phải ở trạng thái `CONFIRMED` (nếu không, ném `InvalidStateException` → `409 INVALID_STATE`).
  - Chuyển `status` thành `CANCELLED`, cộng trả `quantity` vào `showtimes.available_seats`, trả `200 OK` với `BookingResponse`.
- **Ràng buộc CSDL (`schema.sql`):** Bổ sung `CONSTRAINT ck_showtimes_available_seats CHECK (available_seats >= 0)` trên bảng `showtimes`.

### Test bạn đã viết (tên lớp, tên test, mỗi test kiểm tra điều gì)

1. **`ShowtimeLockManagerTest`** (`src/test/java/vn/rikkei/cinemabox/booking/ShowtimeLockManagerTest.java`):
   - `sameShowtimeExecutesMutuallyExclusiveAndCleansUpLockEntries`: 16 luồng vào cùng `showtimeId` (có cả luồng ném lỗi) chỉ có tối đa 1 luồng vào vùng găng tại một thời điểm và `activeLockCount()` về `0` sau khi xong.
   - `differentShowtimesExecuteInParallel`: 2 `showtimeId` khác nhau vào được vùng găng đồng thời và dọn sạch lock sau khi hoàn tất.
   - `exceptionInsideActionPropagatesAndCleansUpLock`: ngoại lệ không bị nuốt và lock entry vẫn được giải phóng khỏi map.

2. **`BookingPhase2ApiTest`** (`src/test/java/vn/rikkei/cinemabox/BookingPhase2ApiTest.java`):
   - `createBookingStandardCustomerReturns201AndDeductsSeats`: đặt vé hợp lệ cho khách `STANDARD` trả `201`, đủ 8 trường `BookingResponse`, trừ đúng `available_seats` và đọc lại được qua `GET /api/bookings/{id}`.
   - `createBookingGoldCustomerGets15PercentDiscountRoundedDown`: kiểm chứng khách `GOLD` giảm 15% và làm tròn xuống tới đồng với giá vé lẻ (`10003 * 85 / 100 = 8502`).
   - `createBookingExactRemainingSeatsSucceedsAndNextBookingReturns409`: đặt đúng bằng số ghế còn lại (8/8) thành công `201`, đặt thêm 1 vé bị từ chối `409 NOT_ENOUGH_SEATS`, ghế giữ nguyên `0`.
   - `createBookingValidationFailedReturns400WithDetails`: thiếu trường hoặc `quantity` ngoài `[1..8]` trả `400 VALIDATION_FAILED`, `details` nêu đúng tên trường, không làm đổi DB.
   - `createBookingCustomerOrShowtimeNotFoundReturns404`: `customerId` hoặc `showtimeId` không tồn tại trả `404 NOT_FOUND`.
   - `createBookingPaymentFailedReturns402AndRollsBackData`: thanh toán vượt hạn mức 1.000.000 trả `402 PAYMENT_FAILED`, rollback hoàn toàn `available_seats` và không tạo vé mới trong `bookings`.
   - `cancelBookingRestoresSeatsAndRejectsInvalidStates`: huỷ vé `CONFIRMED` trả `200` với `status=CANCELLED` và cộng trả ghế; huỷ lần 2 trả `409 INVALID_STATE` không cộng trùng ghế; vé không tồn tại trả `404 NOT_FOUND`.
   - `databaseCheckConstraintRejectsNegativeAvailableSeats`: cập nhật SQL trực tiếp `available_seats = -1` bị H2 chặn bằng `DataIntegrityViolationException`.

3. **`BookingConcurrencyTest`** (`src/test/java/vn/rikkei/cinemabox/BookingConcurrencyTest.java` – chạy HTTP thật qua `TestRestTemplate` và `ExecutorService` + `CountDownLatch`):
   - `concurrentBookingsOnSingleShowtimePreventOversellAndNeverFalselyReject`: 24 luồng cùng đặt 1 vé vào suất có 8 ghế → đúng 8 `201 CONFIRMED` có `paymentRef`, đúng 16 `409 NOT_ENOUGH_SEATS`, `available_seats = 0`.
   - `concurrentBookingsAcrossTwoShowtimesRemainConsistent`: 15 luồng vào suất 7 (8 ghế) và 25 luồng vào suất 13 (19 ghế) chạy đồng thời → cả hai suất bán đúng 8 và 19 vé, không suất nào bán vượt.
   - `concurrentBookingsMixedWithPaymentFailuresKeepConsistentDataAndStatusCodes`: 4 luồng đặt 4 vé (1.000.000 – hợp lệ) trộn với 6 luồng đặt 5 vé (1.250.000 – bị từ chối thanh toán `402`) trên suất có 8 ghế → đúng 2 luồng hợp lệ đạt `201`, 2 luồng hợp lệ hết ghế trả `409`, 6 luồng 5 vé trả `402` hoặc `409`, không có `500`, tổng ghế bán + ghế còn lại = 8.
   - `concurrentCancelRequestsOnlyRestoreSeatsOnce`: 10 luồng huỷ cùng một vé `CONFIRMED` → đúng 1 luồng `200 CANCELLED`, 9 luồng `409 INVALID_STATE`, ghế chỉ hoàn lại đúng 1 lần.

### Nhật ký dùng AI

| # | Bạn hỏi AI điều gì | AI gợi ý gì | Bạn giữ / sửa / bỏ, vì sao |
|---|---|---|---|
| 1 | Rà soát codebase trước Pha 2 và chốt phương án đồng thời cho API đặt vé (`POST /api/bookings`) cùng phần nâng cao `4.3.4`. | AI chỉ ra các phần chưa có ở Pha 2, đề xuất 2 phương án chống bán vượt ghế (`PESSIMISTIC_WRITE` thuần DB vs `per-showtime lock` ở tầng Service kết hợp `@Transactional` và DB `CHECK`), đồng thời cảnh báo cần rà soát ranh giới transaction để tránh nhả lock trước khi commit. | **Giữ** phương án `per-showtime lock` + `@Transactional` + DB `CHECK`, **bỏ** phương án chỉ dùng `PESSIMISTIC_WRITE` DB vì khi nhiều request cùng suất xếp hàng qua `FakePaymentGateway` (~80 ms) sẽ giữ kết nối DB và dễ chạm `LOCK_TIMEOUT=10000` của H2, trong khi `per-showtime lock` vẫn giữ song song giữa các suất khác nhau. **Giới hạn phạm vi:** chỉ triển khai Pha 2 và giữ nguyên các file Pha 1. |
| 2 | Cách thiết kế vòng đời `per-showtime lock` và ranh giới `@Transactional` để không bị race condition, memory leak hay đọc dữ liệu chưa commit. | AI đề xuất tách `ShowtimeLockManager` (dùng `ConcurrentHashMap.compute`/`computeIfPresent` đếm `activeCount` và chỉ xoá entry khi `activeCount == 0`) và tách `BookingTransactionService` (`@Transactional`) khỏi `BookingService` (không `@Transactional`, giữ lock bao ngoài giao dịch), đồng thời gỡ `@Transactional(readOnly = true)` ở mức class trên `BookingService`. | **Giữ** toàn bộ thiết kế tách 2 lớp và cơ chế đếm tham chiếu trong `ShowtimeLockManager`, vì gọi `@Transactional` qua Spring proxy bên trong lock đảm bảo transaction commit/rollback hoàn toàn trước khi nhả lock (tránh self-invocation bỏ qua AOP hoặc mở transaction trước khi vào lock). Đã **kiểm chứng** tính an toàn và không rò rỉ lock bằng `ShowtimeLockManagerTest` (`maxObservedConcurrency == 1`, `activeLockCount() == 0` kể cả khi có ngoại lệ). |
| 3 | Cài đặt nghiệp vụ hoàn tác khi thanh toán lỗi, API huỷ vé `POST /api/bookings/{id}/cancel`, ràng buộc `CHECK (available_seats >= 0)` và sinh bộ test JUnit 5 cho tình huống khó + đồng thời. | AI viết `CreateBookingRequest`, `BookingResponse`, `BookingTransactionService`, cập nhật `BookingController`, `GlobalExceptionHandler`, `schema.sql` (thêm `ck_showtimes_available_seats`) và 3 lớp test (`BookingPhase2ApiTest`, `BookingConcurrencyTest`, `ShowtimeLockManagerTest`). | **Giữ** phần lớn code và test; **sửa/kiểm tra kỹ** luồng `cancel` để cũng đi qua `ShowtimeLockManager` theo `showtimeId` (tránh huỷ trùng hoặc ghi đè `available_seats` khi đặt vé đồng thời) và đặt phép trừ ghế + `saveAndFlush` trước `paymentGateway.charge` để kiểm chứng rollback thực sự. Đã **kiểm chứng** toàn bộ bằng `./gradlew clean test bootJar` (28/28 test xanh, build `cinemabox.jar` thành công). |
