package com.newgen.los.integration;

import com.newgen.los.AppContext;
import com.newgen.los.config.AppConfig;
import com.newgen.los.exception.BusinessRuleException;
import com.newgen.los.exception.InvalidTransitionException;
import com.newgen.los.exception.ValidationException;
import com.newgen.los.model.ApplicationStatus;
import com.newgen.los.model.Customer;
import com.newgen.los.model.Decision;
import com.newgen.los.model.HistoryAction;
import com.newgen.los.model.HistoryEntry;
import com.newgen.los.model.LoanApplication;
import com.newgen.los.model.Product;
import com.newgen.los.model.UtilityRun;
import com.newgen.los.service.DisbursementService.Confirmation;
import com.newgen.los.service.LoanApplicationService.SubmissionResult;
import com.newgen.los.util.FailureSimulator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

// needs a scratch MySQL schema in LOS_TEST_DB_URL (+ LOS_TEST_DB_USER / LOS_TEST_DB_PASSWORD), skipped otherwise
class WorkflowIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 10, 23);
    private static String url;
    private static String user;
    private static String password;

    @TempDir
    Path tmp;

    private AppContext ctx;
    private int mobileSeq = 0;
    private static final String[] NAMES = {"Aarav Sharma", "Diya Verma", "Kabir Mehta", "Ananya Rao", "Rohan Gupta", "Isha Nair"};

    @BeforeAll
    static void checkDatabase() {
        url = System.getenv("LOS_TEST_DB_URL");
        user = System.getenv().getOrDefault("LOS_TEST_DB_USER", "root");
        password = System.getenv().getOrDefault("LOS_TEST_DB_PASSWORD", "");
        assumeTrue(url != null && !url.isBlank(), "LOS_TEST_DB_URL not set, skipping database tests");
    }

    @BeforeEach
    void setUp() throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, password); Statement s = c.createStatement()) {
            s.execute("SET FOREIGN_KEY_CHECKS = 0");
            for (String t : List.of("NG_CORE_BANKING", "system_alert", "utility_run", "application_history",
                    "disbursement", "loan_application", "customer")) {
                s.execute("DROP TABLE IF EXISTS " + t);
            }
            s.execute("SET FOREIGN_KEY_CHECKS = 1");
        }
        ctx = newContext();
        ctx.database().initSchema();
        ctx.clock().setBusinessDate(DAY);
    }

    @AfterEach
    void tearDown() {
        FailureSimulator.disarmAll();
    }

    private AppContext newContext() throws Exception {
        Path rules = tmp.resolve("product-rules.properties");
        if (!Files.exists(rules)) {
            Files.copy(Path.of("config/product-rules.properties"), rules);
        }
        Properties p = new Properties();
        p.setProperty("db.url", url);
        p.setProperty("db.user", user);
        p.setProperty("db.password", password);
        p.setProperty("product.rules.file", rules.toString());
        p.setProperty("export.dir", tmp.resolve("exports").toString());
        p.setProperty("forms.dir", tmp.resolve("forms").toString());
        p.setProperty("branches", "NOI001:Noida Sector 62,DEL002:New Delhi");
        return new AppContext(new AppConfig(p));
    }

    private Customer customer(int age) {
        Customer c = new Customer();
        c.setName(NAMES[mobileSeq % NAMES.length]);
        c.setDateOfBirth(DAY.minusYears(age));
        c.setMobile(String.format("98%08d", ++mobileSeq));
        c.setAddress("Sector 62, Noida");
        c.setKycType("PAN");
        c.setKycNumber("ABCDE1234F");
        return ctx.customers().create(c);
    }

    private LoanApplication draft(Customer c, Product product, String amount, int tenure, String income, String obligations) {
        LoanApplication a = new LoanApplication();
        a.setCustomerId(c.getCustomerId());
        a.setProduct(product);
        a.setBranchCode("NOI001");
        a.setRequestedAmount(new BigDecimal(amount));
        a.setTenureMonths(tenure);
        a.setMonthlyIncome(new BigDecimal(income));
        a.setExistingObligations(new BigDecimal(obligations));
        return ctx.applications().createDraft(a, "MAKER01");
    }

    private LoanApplication approved(Customer c) {
        LoanApplication a = draft(c, Product.PERSONAL, "100000", 12, "30000", "5000");
        ctx.applications().submit(a.getApplicationId(), "MAKER01");
        ctx.decisions().review(a.getApplicationId(), Decision.APPROVE, null, "REV01");
        return ctx.decisions().creditDecision(a.getApplicationId(), Decision.APPROVE, "ok", "CRD01");
    }

    private int count(String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, password);
             Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void happyPathEndsInExitWithOneCoreBankingRow() throws Exception {
        Customer c = customer(30);
        LoanApplication a = draft(c, Product.PERSONAL, "100000", 12, "30000", "5000");
        assertEquals(ApplicationStatus.DRAFT, a.getStatus());

        SubmissionResult r = ctx.applications().submit(a.getApplicationId(), "MAKER01");
        assertTrue(r.assessment().eligible());
        assertEquals(new BigDecimal("8884.88"), r.application().getProposedEmi());
        assertEquals(new BigDecimal("46.28"), r.application().getFoirPercentage());
        assertEquals(ApplicationStatus.UNDER_REVIEW, r.application().getStatus());

        assertEquals(ApplicationStatus.CREDIT_APPROVAL,
                ctx.decisions().review(a.getApplicationId(), Decision.APPROVE, null, "REV01").getStatus());
        LoanApplication sanctioned = ctx.decisions().creditDecision(a.getApplicationId(), Decision.APPROVE, null, "CRD01");
        assertEquals(ApplicationStatus.APPROVED, sanctioned.getStatus());
        assertEquals(0, new BigDecimal("100000").compareTo(sanctioned.getApprovedAmount()));
        assertEquals(12, sanctioned.getTenureMonths());
        assertTrue(Files.exists(Path.of(sanctioned.getApplicationFormPath())), "application form generated");

        Confirmation conf = ctx.disbursements().disburse(a.getApplicationId(), null, "OPS01");
        assertEquals(0, new BigDecimal("100000").compareTo(conf.amount()));
        assertEquals(ApplicationStatus.DISBURSED, ctx.applications().get(a.getApplicationId()).getStatus());

        assertEquals(1, ctx.corePush().runOnce("MANUAL").pushed());
        assertEquals(ApplicationStatus.EXIT, ctx.applications().get(a.getApplicationId()).getStatus());
        assertEquals(0, ctx.corePush().runOnce("MANUAL").pushed());
        assertEquals(1, count("SELECT COUNT(*) FROM NG_CORE_BANKING WHERE application_id = " + a.getApplicationId()));

        List<HistoryAction> actions = ctx.applications().history(a.getApplicationId()).stream()
                .map(HistoryEntry::getAction).toList();
        assertEquals(List.of(HistoryAction.CREATED, HistoryAction.SUBMITTED, HistoryAction.REVIEW_APPROVED,
                HistoryAction.CREDIT_APPROVED, HistoryAction.FORM_GENERATED, HistoryAction.DISBURSED,
                HistoryAction.CORE_BANKING_PUSH, HistoryAction.EXITED), actions);
    }

    @Test
    void ineligibleSubmissionIsRejectedWithEveryFailedRule() {
        Customer c = customer(20);
        LoanApplication a = draft(c, Product.PERSONAL, "100000", 12, "30000", "7000");
        SubmissionResult r = ctx.applications().submit(a.getApplicationId(), "MAKER01");
        assertFalse(r.assessment().eligible());
        assertEquals(2, r.assessment().failedRules().size());
        LoanApplication after = r.application();
        assertEquals(ApplicationStatus.REJECTED, after.getStatus());
        assertEquals(new BigDecimal("52.95"), after.getFoirPercentage());
        assertFalse(after.getEligible());
        List<HistoryEntry> h = ctx.applications().history(a.getApplicationId());
        assertEquals(HistoryAction.SUBMITTED, h.get(1).getAction());
        assertEquals(HistoryAction.AUTO_REJECTED, h.get(2).getAction());
        assertEquals(ApplicationStatus.UNDER_REVIEW, h.get(2).getOldStatus());
    }

    @Test
    void duplicateMobileIsRejected() {
        Customer first = customer(30);
        Customer dup = new Customer();
        dup.setName("Someone Else");
        dup.setDateOfBirth(LocalDate.of(1990, 1, 1));
        dup.setMobile(first.getMobile());
        assertThrows(BusinessRuleException.class, () -> ctx.customers().create(dup));

        Customer bad = new Customer();
        bad.setName("Short Mobile");
        bad.setDateOfBirth(LocalDate.of(1990, 1, 1));
        bad.setMobile("98765");
        assertThrows(ValidationException.class, () -> ctx.customers().create(bad));
    }

    @Test
    void oneActiveApplicationPerProduct() {
        Customer c = customer(30);
        LoanApplication first = draft(c, Product.PERSONAL, "100000", 12, "30000", "5000");
        assertThrows(BusinessRuleException.class, () -> draft(c, Product.PERSONAL, "60000", 12, "30000", "0"));
        draft(c, Product.EDUCATION, "200000", 24, "40000", "0");

        ctx.applications().submit(first.getApplicationId(), "MAKER01");
        ctx.decisions().review(first.getApplicationId(), Decision.REJECT, "Documents missing", "REV01");
        LoanApplication again = draft(c, Product.PERSONAL, "60000", 12, "30000", "0");
        assertEquals(ApplicationStatus.DRAFT, again.getStatus());
    }

    @Test
    void invalidTransitionsAreRefused() {
        Customer c = customer(30);
        LoanApplication a = draft(c, Product.PERSONAL, "100000", 12, "30000", "5000");
        long id = a.getApplicationId();
        assertThrows(InvalidTransitionException.class, () -> ctx.decisions().review(id, Decision.APPROVE, null, "REV01"));
        assertThrows(InvalidTransitionException.class, () -> ctx.disbursements().disburse(id, null, "OPS01"));
        ctx.applications().submit(id, "MAKER01");
        assertThrows(InvalidTransitionException.class, () -> ctx.applications().submit(id, "MAKER01"));
        assertThrows(InvalidTransitionException.class, () -> ctx.applications().updateDraft(id, a, "MAKER01"));
        assertThrows(InvalidTransitionException.class, () -> ctx.decisions().creditDecision(id, Decision.APPROVE, null, "CRD01"));
        assertThrows(InvalidTransitionException.class, () -> ctx.disbursements().disburse(id, null, "OPS01"));
    }

    @Test
    void rejectionNeedsReason() {
        Customer c = customer(30);
        LoanApplication a = draft(c, Product.PERSONAL, "100000", 12, "30000", "5000");
        ctx.applications().submit(a.getApplicationId(), "MAKER01");
        assertThrows(ValidationException.class,
                () -> ctx.decisions().review(a.getApplicationId(), Decision.REJECT, "  ", "REV01"));
        assertEquals(ApplicationStatus.UNDER_REVIEW, ctx.applications().get(a.getApplicationId()).getStatus());
    }

    @Test
    void duplicateAndRepeatedDisbursementAreRefused() throws Exception {
        LoanApplication one = approved(customer(30));
        LoanApplication two = approved(customer(35));
        ctx.disbursements().disburse(one.getApplicationId(), "UTR-0001", "OPS01");
        assertThrows(BusinessRuleException.class, () -> ctx.disbursements().disburse(one.getApplicationId(), "UTR-0002", "OPS01"));
        assertThrows(BusinessRuleException.class, () -> ctx.disbursements().disburse(two.getApplicationId(), "UTR-0001", "OPS01"));
        assertEquals(ApplicationStatus.APPROVED, ctx.applications().get(two.getApplicationId()).getStatus());
        assertEquals(1, count("SELECT COUNT(*) FROM disbursement"));
    }

    @Test
    void failedDisbursementRollsBackEverything() throws Exception {
        LoanApplication a = approved(customer(30));
        int historyBefore = ctx.applications().history(a.getApplicationId()).size();
        FailureSimulator.arm(FailureSimulator.DISBURSEMENT);
        assertThrows(FailureSimulator.SimulatedFailureException.class,
                () -> ctx.disbursements().disburse(a.getApplicationId(), "UTR-ROLLBACK", "OPS01"));
        assertEquals(ApplicationStatus.APPROVED, ctx.applications().get(a.getApplicationId()).getStatus());
        assertEquals(0, count("SELECT COUNT(*) FROM disbursement"));
        assertEquals(historyBefore, ctx.applications().history(a.getApplicationId()).size());

        ctx.disbursements().disburse(a.getApplicationId(), "UTR-ROLLBACK", "OPS01");
        assertEquals(ApplicationStatus.DISBURSED, ctx.applications().get(a.getApplicationId()).getStatus());
    }

    @Test
    void failedSubmissionRollsBack() {
        LoanApplication a = draft(customer(30), Product.PERSONAL, "100000", 12, "30000", "5000");
        FailureSimulator.arm(FailureSimulator.SUBMISSION);
        assertThrows(FailureSimulator.SimulatedFailureException.class,
                () -> ctx.applications().submit(a.getApplicationId(), "MAKER01"));
        LoanApplication after = ctx.applications().get(a.getApplicationId());
        assertEquals(ApplicationStatus.DRAFT, after.getStatus());
        assertEquals(null, after.getProposedEmi());
        assertEquals(1, ctx.applications().history(a.getApplicationId()).size());
    }

    @Test
    void reviewAgeingTwoDaysIsNotOverdueThreeDaysIs() throws Exception {
        LoanApplication a = draft(customer(30), Product.PERSONAL, "100000", 12, "30000", "5000");
        ctx.applications().submit(a.getApplicationId(), "MAKER01");

        ctx.clock().setBusinessDate(DAY.plusDays(2));
        UtilityRun day2 = ctx.reviewMonitor().run("MANUAL");
        assertEquals(1, day2.getApplicationsProcessed());
        assertEquals(0, day2.getAlertsCreated());
        assertTrue(ctx.reports().overdueReviews().isEmpty());

        ctx.clock().setBusinessDate(DAY.plusDays(3));
        UtilityRun day3 = ctx.reviewMonitor().run("MANUAL");
        assertEquals(1, day3.getAlertsCreated());
        assertEquals(1, ctx.reports().overdueReviews().getRows().size());
        String csv = Files.readString(Path.of(day3.getOutputFile()));
        assertTrue(day3.getOutputFile().endsWith("pending_reviews_20261026.csv"));
        assertTrue(csv.contains(",3,Yes"), csv);

        UtilityRun again = ctx.reviewMonitor().run("SCHEDULED");
        assertEquals(0, again.getAlertsCreated());
        assertEquals(1, count("SELECT COUNT(*) FROM system_alert"));
        assertEquals(ApplicationStatus.UNDER_REVIEW, ctx.applications().get(a.getApplicationId()).getStatus());
    }

    @Test
    void dataSurvivesRestart() throws Exception {
        LoanApplication a = draft(customer(30), Product.EDUCATION, "300000", 36, "40000", "2000");
        AppContext restarted = newContext();
        LoanApplication reloaded = restarted.applications().get(a.getApplicationId());
        assertEquals(a.getApplicationNumber(), reloaded.getApplicationNumber());
        assertEquals(0, new BigDecimal("300000").compareTo(reloaded.getRequestedAmount()));
        assertEquals(ApplicationStatus.DRAFT, reloaded.getStatus());
    }

    @Test
    void allSixReportsRun() {
        LoanApplication a = approved(customer(30));
        ctx.disbursements().disburse(a.getApplicationId(), null, "OPS01");
        Customer repeat = customer(40);
        LoanApplication r1 = draft(repeat, Product.PERSONAL, "100000", 12, "30000", "7000");
        ctx.applications().submit(r1.getApplicationId(), "MAKER01");
        draft(repeat, Product.PERSONAL, "80000", 12, "30000", "0");

        assertEquals(3, ctx.reports().applicationRegister(null, null).getRows().size());
        assertEquals(1, ctx.reports().applicationRegister(Product.PERSONAL, ApplicationStatus.REJECTED).getRows().size());
        assertFalse(ctx.reports().productPipeline().get(0).isEmpty());
        assertFalse(ctx.reports().productPipeline().get(1).isEmpty());
        for (String period : List.of("DAILY", "MONTHLY", "QUARTERLY")) {
            assertEquals(1, ctx.reports().disbursements(DAY.minusDays(5), DAY.plusDays(5), period).get(0).getRows().size());
            assertEquals(1, ctx.reports().disbursements(DAY.minusDays(5), DAY.plusDays(5), period).get(1).getRows().size());
        }
        assertEquals(1, ctx.reports().customersWithoutDisbursement().getRows().size());
        assertEquals(1, ctx.reports().repeatApplicants().getRows().size());
    }

    @Test
    void databaseConstraintsBackUpTheJavaChecks() throws Exception {
        LoanApplication a = approved(customer(30));
        try (Connection c = DriverManager.getConnection(url, user, password); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO disbursement (application_id, reference, amount, disbursed_at, disbursed_by) VALUES ("
                    + a.getApplicationId() + ", 'REF-A', 100000, NOW(), 'X')");
            assertThrows(java.sql.SQLIntegrityConstraintViolationException.class, () ->
                    s.executeUpdate("INSERT INTO disbursement (application_id, reference, amount, disbursed_at, disbursed_by) VALUES ("
                            + a.getApplicationId() + ", 'REF-B', 100000, NOW(), 'X')"));
            assertThrows(java.sql.SQLException.class, () ->
                    s.executeUpdate("INSERT INTO customer (name, date_of_birth, mobile, created_at) VALUES ('X', '1990-01-01', '12345', NOW())"));
        }
    }
}
