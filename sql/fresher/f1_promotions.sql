-- F1. Lệnh CREATE TABLE promotions (xem đề). Chỉ tạo bảng promotions, không sửa bảng có sẵn.
USE cinemabox;
CREATE TABLE promotions (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(20) NOT NULL UNIQUE,
    discount_percent INT NOT NULL CHECK (discount_percent BETWEEN 1 AND 50),
    movie_id BIGINT NULL,
    valid_from DATE NOT NULL,
    valid_to DATE NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_promotions_valid_dates CHECK (valid_to >= valid_from),
    CONSTRAINT fk_promotions_movie FOREIGN KEY (movie_id) REFERENCES movies(id)
);