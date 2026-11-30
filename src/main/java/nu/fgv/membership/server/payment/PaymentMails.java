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

import nu.fgv.membership.server.mail.Mailer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * The emails about payments: the reminder and the receipt. They go to the spexare's address in Spexregister, in Swedish,
 * which is what Spexregister knows the member by.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class PaymentMails {

    private static final Logger log = LoggerFactory.getLogger(PaymentMails.class);
    private static final Locale LOCALE = Locale.of("sv");

    private final Mailer mailer;
    private final PaymentSettings properties;
    private final String webUrl;

    public PaymentMails(final Mailer mailer, final PaymentSettings properties,
                        @org.springframework.beans.factory.annotation.Value("${membership.web-url}") final String webUrl) {
        this.mailer = mailer;
        this.properties = properties;
        this.webUrl = webUrl;
    }

    /**
     * What happened that the administrators are told about.
     */
    public enum Event {
        /**
         * A member says they have paid; the treasurer has to find the payment
         */
        REPORTED,
        /**
         * The shop told that someone paid; the membership counts already
         */
        ONLINE,
        /**
         * The shop told about a payment from someone who already was a member that year; a refund may be due
         */
        ALREADY_MEMBER
    }

    /**
     * Tells the administrators that a new account got the default access of its membership (spec 5.12).
     *
     * @param name  who, by name
     * @param years what the membership is for
     */
    public void newMemberNotice(final String name, final String years) {
        for (final String recipient : properties.notifyRecipients()) {
            try {
                mailer.send(recipient, mailer.text(LOCALE, "mail.payment.admin.new_member.subject", name),
                        mailer.text(LOCALE, "mail.payment.admin.new_member.body", name, years, webUrl + "/admin/users"));
            } catch (final MailException e) {
                log.error("Could not tell {} that {} got access", recipient, name, e);
            }
        }
    }

    /**
     * Tells the administrators that a payment was made or reported, whether by "I have paid" or from the shop.
     *
     * @param payer     who paid, by name
     * @param reference the payment request's reference, or the shop's order when nothing was recorded
     * @param years     what it is for
     * @param note      who paid on their behalf, or the shop's order, or null
     */
    public void adminNotice(final Event event, final String payer, final int amount, final String reference, final String years, final String note) {
        final String key = event.name().toLowerCase(Locale.ROOT);
        final String extra = note == null || note.isBlank() ? "" : mailer.text(LOCALE, "mail.payment.admin.note", note);

        for (final String recipient : properties.notifyRecipients()) {
            try {
                mailer.send(recipient, mailer.text(LOCALE, "mail.payment.admin." + key + ".subject", payer, amount),
                        mailer.text(LOCALE, "mail.payment.admin." + key + ".body", payer, amount, reference, years, extra, webUrl + "/treasurer/payments"));
            } catch (final MailException e) {
                log.error("Could not tell {} about a payment from {}", recipient, payer, e);
            }
        }
    }

    public void reminder(final Spexare spexare, final PaymentView request) {
        send(spexare, mailer.text(LOCALE, "mail.payment.reminder.subject", request.reference()),
                mailer.text(LOCALE, "mail.payment.reminder.body", request.amount(), request.reference(),
                        properties.swishNumber() == null ? "" : properties.swishNumber(), otherWays(), webUrl + "/membership/pay/" + request.id()));
    }

    /**
     * Tells someone that an account has been made for them, because they paid online. A separate message from the login
     * service has the link to choose a password.
     */
    public void accountCreated(final String userId, final String email) {
        try {
            mailer.send(email, mailer.text(LOCALE, "mail.account.subject"), mailer.text(LOCALE, "mail.account.body", webUrl));
        } catch (final MailException e) {
            log.error("Could not tell {} that an account was created", userId, e);
        }
    }

    /**
     * A request to pay with a personal link that the board made.
     */
    public boolean paymentLink(final Spexare spexare, final PaymentView request, final String link) {
        return sendLink(spexare, mailer.text(LOCALE, "mail.link.subject"), mailer.text(LOCALE, "mail.link.body", request.amount(), request.reference(), link,
                request.memberships().stream().map(item -> String.valueOf(item.year())).reduce((a, b) -> a + ", " + b).orElse("")));
    }

    /**
     * The account will be disabled on the payment deadline unless the year is paid (spec 5.14).
     *
     * @param deadline the day it is disabled, as text
     */
    public boolean unpaidWarning(final Spexare spexare, final PaymentView request, final String link, final String deadline, final int year) {
        return sendLink(spexare, mailer.text(LOCALE, "mail.unpaid.warning.subject", String.valueOf(year)),
                mailer.text(LOCALE, "mail.unpaid.warning.body", String.valueOf(year), deadline) + "\n\n" + renewalDetails(request.amount(), request.reference(), link));
    }

    /**
     * The account was disabled because the year is not paid; paying enables it again (spec 5.14).
     */
    public boolean unpaidDisabled(final Spexare spexare, final PaymentView request, final String link, final int year) {
        return sendLink(spexare, mailer.text(LOCALE, "mail.unpaid.disabled.subject"),
                mailer.text(LOCALE, "mail.unpaid.disabled.body", String.valueOf(year)) + "\n\n" + renewalDetails(request.amount(), request.reference(), link));
    }

    /**
     * The renewal reminder: the board's greeting, then the payment details and the personal link, which the board cannot
     * change.
     *
     * @param subject the subject the board wrote
     * @param intro   the greeting the board wrote, as it is (not a message pattern)
     */
    public boolean renewal(final Spexare spexare, final PaymentView request, final String link, final String subject, final String intro) {
        return sendLink(spexare, subject, intro.strip() + "\n\n" + renewalDetails(request.amount(), request.reference(), link));
    }

    public String renewalSubject() {
        return mailer.text(LOCALE, "mail.renewal.subject");
    }

    public String renewalIntro(final int year) {
        return mailer.text(LOCALE, "mail.renewal.intro", String.valueOf(year));
    }

    public String renewalDetails(final int amount, final String reference, final String link) {
        return mailer.text(LOCALE, "mail.renewal.details", amount, reference, link);
    }

    /**
     * What stands for the personal link in the preview of a renewal reminder.
     */
    public String renewalExampleLink() {
        return mailer.text(LOCALE, "mail.renewal.example-link");
    }

    private boolean sendLink(final Spexare spexare, final String subject, final String body) {
        if (spexare.email() == null || spexare.email().isBlank()) {
            return false;
        }
        try {
            mailer.send(spexare.email(), subject, body);
            return true;
        } catch (final MailException e) {
            log.error("Could not send a payment link to spexare {}", spexare.id(), e);
            return false;
        }
    }

    /**
     * The ways to pay besides Swish that are set: bankgiro, and a bank account for direct transfers.
     */
    private String otherWays() {
        final StringBuilder ways = new StringBuilder();

        if (properties.bankgiro() != null && !properties.bankgiro().isBlank()) {
            ways.append("\nBankgiro: ").append(properties.bankgiro());
        }
        if (properties.bankAccount() != null && !properties.bankAccount().isBlank()) {
            ways.append("\nBankkonto: ").append(properties.bankAccount());
        }
        return ways.toString();
    }

    public void receipt(final Spexare spexare, final PaymentView request) {
        send(spexare, mailer.text(LOCALE, "mail.payment.receipt.subject"),
                mailer.text(LOCALE, "mail.payment.receipt.body", request.amount(), request.reference(),
                        request.memberships().stream().map(item -> item.lifetime() ? "livstid från " + item.year() : String.valueOf(item.year()))
                                .reduce((a, b) -> a + ", " + b).orElse("")));
    }

    private void send(final Spexare spexare, final String subject, final String body) {
        if (spexare.email() == null || spexare.email().isBlank()) {
            log.warn("Spexare {} has no email address, could not send \"{}\"", spexare.id(), subject);
            return;
        }
        try {
            mailer.send(spexare.email(), subject, body);
        } catch (final MailException e) {
            log.error("Could not send \"{}\" to spexare {}", subject, spexare.id(), e);
        }
    }
}
