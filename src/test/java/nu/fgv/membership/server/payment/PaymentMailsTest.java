/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package nu.fgv.membership.server.payment;

import nu.fgv.membership.server.FakeKeycloakAdmin;
import nu.fgv.membership.server.config.MembershipProperties;
import nu.fgv.membership.server.mail.Mailer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class PaymentMailsTest {

    private final PaymentSettings properties = PaymentSettings.fixed(new PaymentProperties("123", "456", "FGV", "http://qr", Duration.ofDays(3), "FGV"), List.of());
    private final JavaMailSender sender = mock(JavaMailSender.class);
    private final FakeKeycloakAdmin keycloak = new FakeKeycloakAdmin();

    private PaymentMails mails(final String... recipients) {
        return mails(keycloak, recipients);
    }

    private PaymentMails mails(final nu.fgv.membership.server.keycloak.KeycloakAdmin directory, final String... recipients) {
        final ResourceBundleMessageSource messages = new ResourceBundleMessageSource();

        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        messages.setFallbackToSystemLocale(false);

        final MembershipProperties membership = new MembershipProperties("https://medlem.example", null, null, null,
                new MembershipProperties.Mail("noreply@fgv.nu"), List.of(), null);

        return new PaymentMails(new Mailer(sender, messages, membership), directory, PaymentSettings.fixed(new PaymentProperties("123", "456", "FGV", "http://qr", Duration.ofDays(3), "FGV"), List.of(recipients)), "https://medlem.example");
    }

    private List<SimpleMailMessage> sent(final int times) {
        final ArgumentCaptor<SimpleMailMessage> message = ArgumentCaptor.forClass(SimpleMailMessage.class);

        verify(sender, times(times)).send(message.capture());
        return message.getAllValues();
    }

    @Test
    void everyAdministratorIsToldAboutAReportedPayment() {
        mails("a@fgv.nu", "b@fgv.nu").adminNotice(PaymentMails.Event.REPORTED, "Greta Garbo", 200, "FGV26ABCD", "2026", "Betalat av Partner");

        assertThat(sent(2)).extracting(message -> message.getTo()[0]).containsExactly("a@fgv.nu", "b@fgv.nu");
    }

    @Test
    void theMessageNamesWhoPaidHowMuchAndWhereToFindIt() {
        mails("a@fgv.nu").adminNotice(PaymentMails.Event.ONLINE, "Greta Garbo", 200, "FGV26ABCD", "2026", "Online: order-1");

        final SimpleMailMessage message = sent(1).getFirst();

        assertThat(message.getSubject()).contains("Greta Garbo");
        assertThat(message.getText()).contains("FGV26ABCD", "2026", "Online: order-1", "https://medlem.example/treasurer/payments");
    }

    @Test
    void withoutRecipientsNothingIsSent() {
        mails().adminNotice(PaymentMails.Event.REPORTED, "Greta Garbo", 200, "FGV26ABCD", "2026", null);

        verify(sender, never()).send(org.mockito.ArgumentMatchers.any(SimpleMailMessage.class));
    }

    @Test
    void aMailRelayThatRefusesDoesNotStopThePayment() {
        doThrow(new MailSendException("down")).when(sender).send(org.mockito.ArgumentMatchers.any(SimpleMailMessage.class));

        assertThatCode(() -> mails("a@fgv.nu", "b@fgv.nu").adminNotice(PaymentMails.Event.REPORTED, "Greta", 200, "R", "2026", null))
                .doesNotThrowAnyException();
        sent(2);
    }

    private final Spexare greta = new Spexare("sp-1", "Greta", "Garbo", "Greta@Example.org");
    private final PaymentView request = new PaymentView("r1", "FGV26ABCD", 2000, PaymentStatus.OPEN, java.time.Instant.EPOCH, null, null, "sp-1", null,
            List.of(new PaymentView.Item("m1", 2026, true, "PENDING", "sp-1", false)), null, null, 0, null, false, false, null, null, 0);

    private void gretaHasAnAccountIn(final String language) {
        final String id = keycloak.createUser("greta@example.org", "Greta", "Garbo", language);

        assertThat(keycloak.findUser(id)).isPresent();
    }

    @Test
    void everyMailToAMemberIsInTheLanguageOfTheirAccount() {
        gretaHasAnAccountIn("en");

        final PaymentMails mails = mails();

        mails.reminder(greta, request);
        mails.receipt(greta, request);
        mails.paymentLink(greta, request, "https://medlem.example/pay/x");
        mails.unpaidWarning(greta, request, "https://medlem.example/pay/x", "2026-03-31", 2026);
        mails.unpaidDisabled(greta, request, "https://medlem.example/pay/x", 2026);
        mails.renewal(greta, request, "https://medlem.example/pay/x", 2026, null, null);

        final List<SimpleMailMessage> sent = sent(6);

        assertThat(sent).allSatisfy(message -> assertThat(message.getText()).startsWith("Hi!").doesNotContain("Belopp").doesNotContain("livstid"));
        assertThat(sent.get(0).getText()).contains("Bank account: 456").contains("Amount: 2,000 kr");
        assertThat(sent.get(1).getText()).contains("life from 2026");
        assertThat(sent.get(5).getSubject()).isEqualTo("Renew your FGV membership");
    }

    @Test
    void someoneWithoutAnAccountIsWrittenToInSwedish() {
        mails().receipt(greta, request);

        assertThat(sent(1).getFirst().getText()).startsWith("Hej!").contains("livstid från 2026");
    }

    @Test
    void theLanguageInHandIsUsedWithoutLookingItUp() {
        gretaHasAnAccountIn("sv");
        mails().receipt(greta.withLanguage("en"), request);

        assertThat(sent(1).getFirst().getText()).startsWith("Hi!");
    }

    @Test
    void aMailIsSentInSwedishWhenTheLanguageCannotBeRead() {
        final nu.fgv.membership.server.keycloak.KeycloakAdmin down = mock(nu.fgv.membership.server.keycloak.KeycloakAdmin.class);

        org.mockito.Mockito.when(down.findUserByEmail(anyString())).thenThrow(new IllegalStateException("down"));
        mails(down).receipt(greta, request);

        assertThat(sent(1).getFirst().getText()).startsWith("Hej!");
    }

    @Test
    void whatTheBoardWroteInARenewalIsSentAsItIsAndTheRestInTheMembersLanguage() {
        gretaHasAnAccountIn("en");
        mails().renewal(greta, request, "https://medlem.example/pay/x", 2026, "Dags igen!", "Hej {0}, det är dags.");

        final SimpleMailMessage message = sent(1).getFirst();

        assertThat(message.getSubject()).isEqualTo("Dags igen!");
        assertThat(message.getText()).startsWith("Hej {0}, det är dags.").contains("Amount: 2,000 kr");
    }
}
