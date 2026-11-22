package com.game3alhaq.service;

import com.game3alhaq.entity.StaffEmail;
import com.game3alhaq.repository.StaffEmailRepository;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.javamail.JavaMailSender;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MailServiceTest {

    @Mock
    private JavaMailSender mailSender;

    @Mock
    private StaffEmailRepository staffEmailRepository;

    private MailService mailService;
    private MailService.BookingMailPayload samplePayload;

    @BeforeEach
    void setUp() {
        mailService = new MailService(mailSender, staffEmailRepository);
        lenient().when(mailSender.createMimeMessage())
                .thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));

        samplePayload = new MailService.BookingMailPayload(
                "DAR-TEST99",
                "محمد السالمي",
                "customer@example.com",
                "96891234567",
                "12345678",
                "katbketab",
                "قاعة المجلس العام",
                LocalDate.now().plusDays(10),
                LocalDate.now().plusDays(10),
                18,
                21,
                3,
                BigDecimal.valueOf(75),
                "OMR",
                "ملاحظات تجريبية",
                "PENDING_APPROVAL",
                true
        );
    }

    @Test
    @DisplayName("New pending booking sends alert email to every configured staff email")
    void sendNewPendingBookingAlertToStaff_SendsToAllStaff() {
        StaffEmail s1 = StaffEmail.builder().id(1L).fullName("مدير 1").email("admin1@game3alhaq.com").build();
        StaffEmail s2 = StaffEmail.builder().id(2L).fullName("مدير 2").email("admin2@game3alhaq.com").build();
        when(staffEmailRepository.findAll()).thenReturn(List.of(s1, s2));

        mailService.sendNewPendingBookingAlertToStaff(samplePayload);

        verify(mailSender, times(2)).send(any(MimeMessage.class));
    }

    @Test
    @DisplayName("Booking confirmation sends email to customer and staff list")
    void sendBookingConfirmation_SendsToCustomerAndStaff() {
        StaffEmail s1 = StaffEmail.builder().id(1L).fullName("مدير 1").email("admin1@game3alhaq.com").build();
        when(staffEmailRepository.findAll()).thenReturn(List.of(s1));

        mailService.sendBookingConfirmation(samplePayload);

        verify(mailSender, times(2)).send(any(MimeMessage.class));
    }

    @Test
    @DisplayName("Booking rejection sends email to customer with rejection reason")
    void sendBookingRejection_SendsToCustomer() {
        mailService.sendBookingRejection(samplePayload, "إيصال التحويل غير واضح");

        verify(mailSender, times(1)).send(any(MimeMessage.class));
    }
}
