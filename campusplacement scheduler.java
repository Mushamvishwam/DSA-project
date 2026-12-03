import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.*;

/**
 * Campus Placement Scheduler
 * Automated interview scheduling, conflict resolution and placement drive management.
 *
 * Features:
 *  - Student / Company / Panel / Venue management
 *  - Eligibility filtering (CGPA, branch, backlogs)
 *  - Automatic slot allocation round by round with conflict detection
 *    (student, panel and venue can never be double-booked)
 *  - Real-time rescheduling with conflict checks
 *  - Notifications (email/SMS simulated on console) and reminders
 *  - Round results and placement analytics (company-wise, branch-wise)
 *
 * Compile: javac CampusPlacementScheduler.java
 * Run    : java CampusPlacementScheduler
 */
public class CampusPlacementScheduler {

    // ===================== MODEL =====================

    static class Student {
        final String id, name, branch, email, phone;
        final double cgpa;
        final int backlogs;
        String resume;

        Student(String id, String name, String branch, double cgpa, int backlogs, String email, String phone) {
            this.id = id; this.name = name; this.branch = branch; this.cgpa = cgpa;
            this.backlogs = backlogs; this.email = email; this.phone = phone;
        }
        @Override public String toString() { return name + " (" + id + ", " + branch + ", CGPA " + cgpa + ")"; }
    }

    record Round(String name, int durationMins) {}

    static class Panel {
        final String name;
        Panel(String name) { this.name = name; }
    }

    static class Venue {
        final String name;
        Venue(String name) { this.name = name; }
    }

    static class Company {
        final String name;
        final double minCgpa;
        final int maxBacklogs;
        final Set<String> branches;
        final List<Round> rounds = new ArrayList<>();
        final List<Panel> panels = new ArrayList<>();
        final LocalDate driveDate;

        Company(String name, double minCgpa, int maxBacklogs, Set<String> branches, LocalDate driveDate) {
            this.name = name; this.minCgpa = minCgpa; this.maxBacklogs = maxBacklogs;
            this.branches = branches; this.driveDate = driveDate;
        }

        boolean isEligible(Student s) {
            return s.cgpa >= minCgpa && s.backlogs <= maxBacklogs && branches.contains(s.branch);
        }
    }

    enum Status { SCHEDULED, CLEARED, REJECTED, OFFERED, ABSENT }

    static class Slot {
        final Student student; final Company company; final Round round;
        Panel panel; Venue venue; LocalDateTime start, end;
        Status status = Status.SCHEDULED;

        Slot(Student s, Company c, Round r, Panel p, Venue v, LocalDateTime start) {
            this.student = s; this.company = c; this.round = r; this.panel = p; this.venue = v;
            this.start = start; this.end = start.plusMinutes(r.durationMins());
        }
        boolean overlaps(LocalDateTime s, LocalDateTime e) { return start.isBefore(e) && s.isBefore(end); }
        @Override public String toString() {
            return String.format("%-12s | %-10s | %-14s | %s-%s | %-8s | %-9s | %s",
                    student.name, company.name, round.name(), start.format(TIME), end.format(TIME),
                    panel.name, venue.name, status);
        }
    }

    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd MMM HH:mm");
    static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    // ===================== NOTIFICATIONS =====================

    static class Notifier {
        static void email(Student s, String subject, String body) {
            System.out.printf("  [EMAIL -> %s] %s : %s%n", s.email, subject, body);
        }
        static void sms(Student s, String msg) {
            System.out.printf("  [SMS   -> %s] %s%n", s.phone, msg);
        }
        static void notifySlot(Slot sl, String prefix) {
            String msg = prefix + sl.company.name + " " + sl.round.name() + " on " + sl.start.format(TIME)
                    + " at " + sl.venue.name + " (" + sl.panel.name + ")";
            email(sl.student, "Interview update", msg);
            sms(sl.student, msg);
        }
    }

    // ===================== SCHEDULER =====================

    static class Scheduler {
        static final LocalTime DAY_START = LocalTime.of(9, 0);
        static final LocalTime DAY_END = LocalTime.of(17, 0);
        static final LocalTime LUNCH_START = LocalTime.of(13, 0);
        static final LocalTime LUNCH_END = LocalTime.of(14, 0);
        static final int STEP_MINS = 15;
        static final int GAP_BETWEEN_ROUNDS = 30;
        static final int MAX_DAYS = 5;

        final List<Venue> venues = new ArrayList<>();
        final List<Slot> slots = new ArrayList<>();

        // ---- conflict detection ----
        Optional<String> findConflict(Slot ignore, Student st, Panel p, Venue v, LocalDateTime s, LocalDateTime e) {
            // check the student first so the most useful message is reported
            for (Slot x : slots)
                if (x != ignore && x.overlaps(s, e) && x.student == st)
                    return Optional.of("Student " + st.name + " already has " + x.company.name + " " + x.round.name());
            for (Slot x : slots)
                if (x != ignore && x.overlaps(s, e) && x.panel == p)
                    return Optional.of("Panel " + p.name + " is busy with " + x.student.name);
            for (Slot x : slots)
                if (x != ignore && x.overlaps(s, e) && x.venue == v)
                    return Optional.of("Venue " + v.name + " is occupied");
            return Optional.empty();
        }

        boolean withinWorkingHours(LocalDateTime s, LocalDateTime e) {
            if (!s.toLocalDate().equals(e.toLocalDate())) return false;
            LocalTime a = s.toLocalTime(), b = e.toLocalTime();
            boolean inDay = !a.isBefore(DAY_START) && !b.isAfter(DAY_END);
            boolean hitsLunch = a.isBefore(LUNCH_END) && LUNCH_START.isBefore(b);
            return inDay && !hitsLunch;
        }

        // ---- automatic allocation for one company drive ----
        List<Slot> allocate(Company c, List<Student> candidates) {
            List<Student> eligible = candidates.stream().filter(c::isEligible).collect(Collectors.toList());
            System.out.println("\n== Drive: " + c.name + " | eligible " + eligible.size() + "/" + candidates.size() + " ==");
            candidates.stream().filter(s -> !c.isEligible(s))
                    .forEach(s -> System.out.println("  Not eligible: " + s));

            List<Slot> created = new ArrayList<>();
            Map<Student, LocalDateTime> earliest = new HashMap<>();
            LocalDateTime base = c.driveDate.atTime(DAY_START);
            eligible.forEach(s -> earliest.put(s, base));

            for (Round r : c.rounds) {
                for (Student s : eligible) {
                    Slot sl = findSlot(c, s, r, earliest.get(s));
                    if (sl == null) {
                        System.out.println("  !! No free slot for " + s.name + " in " + r.name());
                        continue;
                    }
                    slots.add(sl);
                    created.add(sl);
                    earliest.put(s, sl.end.plusMinutes(GAP_BETWEEN_ROUNDS));
                    Notifier.notifySlot(sl, "Scheduled: ");
                }
            }
            return created;
        }

        Slot findSlot(Company c, Student s, Round r, LocalDateTime from) {
            LocalDateTime t = from;
            LocalDateTime limit = c.driveDate.plusDays(MAX_DAYS).atTime(DAY_END);
            while (t.isBefore(limit)) {
                LocalDateTime end = t.plusMinutes(r.durationMins());
                if (!withinWorkingHours(t, end)) { t = nextWorkingStart(t); continue; }
                for (Panel p : c.panels)
                    for (Venue v : venues)
                        if (findConflict(null, s, p, v, t, end).isEmpty())
                            return new Slot(s, c, r, p, v, t);
                t = t.plusMinutes(STEP_MINS);
            }
            return null;
        }

        LocalDateTime nextWorkingStart(LocalDateTime t) {
            LocalTime lt = t.toLocalTime();
            if (lt.isBefore(DAY_START)) return t.toLocalDate().atTime(DAY_START);
            if (lt.isBefore(LUNCH_END) && !lt.isBefore(LUNCH_START.minusMinutes(180))) {
                // inside or approaching lunch: if it can't fit before lunch, jump to after lunch
                if (!lt.isBefore(LUNCH_START) || lt.plusMinutes(STEP_MINS).isAfter(LUNCH_START))
                    return t.toLocalDate().atTime(LUNCH_END);
                return t.plusMinutes(STEP_MINS);
            }
            if (lt.isBefore(DAY_END)) return t.plusMinutes(STEP_MINS);
            return t.toLocalDate().plusDays(1).atTime(DAY_START);
        }

        // ---- real-time rescheduling ----
        boolean reschedule(Slot sl, LocalDateTime newStart) {
            LocalDateTime newEnd = newStart.plusMinutes(sl.round.durationMins());
            if (!withinWorkingHours(newStart, newEnd)) {
                System.out.println("  Reschedule REJECTED: outside working hours / lunch break");
                return false;
            }
            Optional<String> conflict = findConflict(sl, sl.student, sl.panel, sl.venue, newStart, newEnd);
            if (conflict.isPresent()) {
                System.out.println("  Reschedule REJECTED: " + conflict.get());
                return false;
            }
            sl.start = newStart; sl.end = newEnd;
            Notifier.notifySlot(sl, "RESCHEDULED: ");
            return true;
        }

        // ---- reminders ----
        void sendReminders(LocalDateTime now, int withinMins) {
            System.out.println("\n-- Reminders (next " + withinMins + " mins from " + now.format(TIME) + ") --");
            slots.stream()
                    .filter(s -> s.status == Status.SCHEDULED)
                    .filter(s -> !s.start.isBefore(now) && s.start.isBefore(now.plusMinutes(withinMins)))
                    .forEach(s -> Notifier.sms(s.student, "Reminder: " + s.company.name + " " + s.round.name()
                            + " at " + s.start.format(HM) + ", " + s.venue.name));
        }

        // ---- calendar view ----
        void printCalendar(LocalDate day) {
            System.out.println("\n== Calendar for " + day + " ==");
            slots.stream().filter(s -> s.start.toLocalDate().equals(day))
                    .sorted(Comparator.comparing((Slot s) -> s.start).thenComparing(s -> s.panel.name))
                    .forEach(s -> System.out.println("  " + s));
        }

        // ---- round progression ----
        /** Marks the slot result; if cleared and a next round exists, the student is already scheduled. */
        void recordResult(Slot sl, Status result) {
            sl.status = result;
            Notifier.email(sl.student, "Result: " + sl.company.name + " " + sl.round.name(), result.toString());
        }

        // ---- analytics ----
        void report(List<Company> companies) {
            System.out.println("\n== Placement Report ==");
            System.out.println("Company-wise (participants / offers):");
            for (Company c : companies) {
                long participants = slots.stream().filter(s -> s.company == c).map(s -> s.student).distinct().count();
                long offers = slots.stream().filter(s -> s.company == c && s.status == Status.OFFERED).count();
                System.out.printf("  %-10s participants=%d offers=%d%n", c.name, participants, offers);
            }
            System.out.println("Branch-wise offers:");
            slots.stream().filter(s -> s.status == Status.OFFERED)
                    .collect(Collectors.groupingBy(s -> s.student.branch, TreeMap::new, Collectors.counting()))
                    .forEach((b, n) -> System.out.println("  " + b + " : " + n));
            long total = slots.stream().map(s -> s.student).distinct().count();
            long attended = slots.stream().filter(s -> s.status != Status.ABSENT && s.status != Status.SCHEDULED)
                    .map(s -> s.student).distinct().count();
            System.out.println("Attendance: " + attended + " of " + total + " scheduled students attended at least one round");
        }
    }

    // ===================== DEMO =====================

    public static void main(String[] args) {
        // Students
        List<Student> students = List.of(
                new Student("S01", "Asha",   "CSE",  8.9, 0, "asha@klh.edu.in",   "+91-90000-00001"),
                new Student("S02", "Bharat", "CSE",  7.4, 0, "bharat@klh.edu.in", "+91-90000-00002"),
                new Student("S03", "Chitra", "ECE",  8.2, 0, "chitra@klh.edu.in", "+91-90000-00003"),
                new Student("S04", "Dev",    "CSE",  9.1, 1, "dev@klh.edu.in",    "+91-90000-00004"),
                new Student("S05", "Esha",   "IT",   8.0, 0, "esha@klh.edu.in",   "+91-90000-00005"),
                new Student("S06", "Farhan", "MECH", 7.9, 0, "farhan@klh.edu.in", "+91-90000-00006"));

        LocalDate day1 = LocalDate.of(2026, 12, 14);

        // Companies (note: both companies want the same students -> triggers cross-company conflict handling)
        Company techCorp = new Company("TechCorp", 7.5, 0, Set.of("CSE", "IT", "ECE"), day1);
        techCorp.rounds.add(new Round("Technical", 45));
        techCorp.rounds.add(new Round("HR", 30));
        techCorp.panels.add(new Panel("T-Panel-1"));
        techCorp.panels.add(new Panel("T-Panel-2"));

        Company dataSoft = new Company("DataSoft", 7.0, 1, Set.of("CSE", "IT", "MECH"), day1);
        dataSoft.rounds.add(new Round("Aptitude-Int", 30));
        dataSoft.rounds.add(new Round("HR", 30));
        dataSoft.panels.add(new Panel("D-Panel-1"));

        Scheduler scheduler = new Scheduler();
        scheduler.venues.add(new Venue("Room-101"));
        scheduler.venues.add(new Venue("Room-102"));

        List<Company> companies = List.of(techCorp, dataSoft);

        // Automatic allocation
        List<Slot> techSlots = scheduler.allocate(techCorp, students);
        List<Slot> dataSlots = scheduler.allocate(dataSoft, students);

        scheduler.printCalendar(day1);
        scheduler.printCalendar(day1.plusDays(1));

        // Demonstrate conflict detection on manual reschedule
        System.out.println("\n-- Rescheduling attempts --");
        Slot first = techSlots.get(0);
        Slot clash = dataSlots.stream().filter(s -> s.student == first.student).findFirst().orElse(null);
        System.out.println("Move " + first.student.name + "'s TechCorp round onto her own DataSoft slot:");
        if (clash != null) scheduler.reschedule(first, clash.start);
        System.out.println("Move it to 10:00 next day (free):");
        scheduler.reschedule(first, day1.plusDays(1).atTime(10, 0));

        // Reminders
        scheduler.sendReminders(day1.atTime(8, 30), 60);

        // Results
        techSlots.forEach(s -> scheduler.recordResult(s, s.round.name().equals("HR") ? Status.OFFERED : Status.CLEARED));
        dataSlots.stream().limit(2).forEach(s -> scheduler.recordResult(s, Status.ABSENT));

        scheduler.report(companies);
    }
}