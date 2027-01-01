import java.util.Calendar;
import java.util.TimeZone;

import ph.opendtv.server.ScanSchedule;

public final class ScanScheduleSelfTest {
    public static void main(String[] args) {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Calendar sunday = calendar(2027, Calendar.JANUARY, 3, 3, 0);
        check(ScanSchedule.isDue(sunday, "weekly", "03:00", Calendar.SUNDAY, 1, ""),
                "weekly scan is due at the selected local time");
        check(!ScanSchedule.isDue(sunday, "weekly", "03:01", Calendar.SUNDAY, 1, ""),
                "weekly scan does not run before its time");
        check(!ScanSchedule.isDue(sunday, "weekly", "03:00", Calendar.MONDAY, 1, ""),
                "weekly scan waits for its selected weekday");
        check(!ScanSchedule.isDue(sunday, "weekly", "03:00", Calendar.SUNDAY, 1,
                        ScanSchedule.dateKey(sunday)),
                "weekly scan runs at most once on a scheduled day");

        Calendar februaryEnd = calendar(2027, Calendar.FEBRUARY, 28, 4, 0);
        check(ScanSchedule.isDue(februaryEnd, "monthly", "03:00", Calendar.SUNDAY, 31, ""),
                "monthly day 31 falls back to the last day of a shorter month");
        Calendar marchFirst = calendar(2027, Calendar.MARCH, 1, 4, 0);
        check(!ScanSchedule.isDue(marchFirst, "monthly", "03:00", Calendar.SUNDAY, 31, ""),
                "monthly scan does not run on an unrelated day");
        check(!ScanSchedule.isDue(sunday, "daily", "03:00", Calendar.SUNDAY, 1, ""),
                "daily schedules are not accepted");
    }

    private static Calendar calendar(int year, int month, int day, int hour, int minute) {
        Calendar result = Calendar.getInstance();
        result.clear();
        result.set(year, month, day, hour, minute);
        return result;
    }

    private static void check(boolean result, String description) {
        if (!result) throw new AssertionError(description);
        System.out.println("ok: " + description);
    }
}
