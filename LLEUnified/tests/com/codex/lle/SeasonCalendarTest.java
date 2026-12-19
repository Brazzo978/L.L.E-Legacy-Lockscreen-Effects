package com.codex.lle;

import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.TimeZone;

/** The calendar choice must agree across automatic doodle, effect, audio and preview. */
public final class SeasonCalendarTest {
    private SeasonCalendarTest() {
    }

    public static void main(String[] args) {
        checkChristmasGreeting();
        assertSeason("Italy in mid-August", SeasonCalendar.SUMMER,
                SeasonCalendar.EUROPE_AMERICA, 2026, 8, 15);
        assertSeason("China in mid-August", SeasonCalendar.AUTUMN,
                SeasonCalendar.CHINA_TRADITIONAL_APPROXIMATE, 2026, 8, 15);
        assertSeason("Italy starts autumn Sep 1", SeasonCalendar.AUTUMN,
                SeasonCalendar.EUROPE_AMERICA, 2026, 9, 1);
        assertSeason("Italy stays summer Aug 31", SeasonCalendar.SUMMER,
                SeasonCalendar.EUROPE_AMERICA, 2026, 8, 31);
        assertSeason("China starts spring near Li Chun", SeasonCalendar.SPRING,
                SeasonCalendar.CHINA_TRADITIONAL_APPROXIMATE, 2026, 2, 4);
        assertSeason("China starts summer near Li Xia", SeasonCalendar.SUMMER,
                SeasonCalendar.CHINA_TRADITIONAL_APPROXIMATE, 2026, 5, 5);
        assertSeason("China starts autumn near Li Qiu", SeasonCalendar.AUTUMN,
                SeasonCalendar.CHINA_TRADITIONAL_APPROXIMATE, 2026, 8, 7);
        assertSeason("China starts winter near Li Dong", SeasonCalendar.WINTER,
                SeasonCalendar.CHINA_TRADITIONAL_APPROXIMATE, 2026, 11, 7);
        assertSeason("explicit winter is not remapped", SeasonCalendar.WINTER,
                SeasonCalendar.EUROPE_AMERICA, 2026, 8, 15,
                SeasonCalendar.WINTER);
        if (SeasonCalendar.normalize(99) != SeasonCalendar.EUROPE_AMERICA) {
            throw new AssertionError("unknown calendar must fall back to Europe/America");
        }
        assertWinterBackdrop(false, 2026, Calendar.NOVEMBER, 30);
        assertWinterBackdrop(true, 2026, Calendar.DECEMBER, 1);
        assertWinterBackdrop(true, 2026, Calendar.DECEMBER, 31);
        assertWinterBackdrop(true, 2027, Calendar.JANUARY, 1);
        assertWinterBackdrop(true, 2027, Calendar.JANUARY, 8);
        assertWinterBackdrop(false, 2027, Calendar.JANUARY, 9);
        Calendar duringSeason = new GregorianCalendar(2027, Calendar.JANUARY, 8);
        Calendar outsideSeason = new GregorianCalendar(2027, Calendar.JANUARY, 9);
        if (!SeasonCalendar.AppTheme.CHRISTMAS.christmasActive(true, outsideSeason)
                || SeasonCalendar.AppTheme.CHRISTMAS.christmasActive(false, outsideSeason)
                || SeasonCalendar.AppTheme.fromPreference("unknown").christmasActive(
                        true, outsideSeason)
                || !SeasonCalendar.AppTheme.AUTOMATIC.christmasActive(false, duringSeason)) {
            throw new AssertionError("incorrect seasonal app theme override");
        }
        SeasonCalendar.AppTheme off = SeasonCalendar.AppTheme.fromPreference("off");
        if (off != SeasonCalendar.AppTheme.OFF || off.christmasActive(true, duringSeason)
                || off.christmasActive(true, outsideSeason)
                || !off.christmasActive(false, duringSeason)) {
            throw new AssertionError("Off must suppress Christmas only while the override is available");
        }
    }

    private static void checkChristmasGreeting() {
        Calendar local = new GregorianCalendar(TimeZone.getTimeZone("Europe/Rome"));
        local.clear();
        local.set(2026, Calendar.DECEMBER, 24, 23, 59);
        if (SeasonCalendar.christmasGreetingDue(local, 0)) throw new AssertionError("Christmas Eve");
        local.add(Calendar.MINUTE, 1);
        if (!SeasonCalendar.christmasGreetingDue(local, 0)
                || SeasonCalendar.christmasGreetingDue(local, 2026)) {
            throw new AssertionError("First opening on Christmas Day");
        }
        Calendar otherZone = (Calendar) local.clone();
        otherZone.setTimeZone(TimeZone.getTimeZone("America/New_York"));
        if (SeasonCalendar.christmasGreetingDue(otherZone, 0)) throw new AssertionError("Local date");
        local.add(Calendar.MINUTE, 1439);
        if (!SeasonCalendar.christmasGreetingDue(local, 2025)) throw new AssertionError("Late opening");
        local.add(Calendar.MINUTE, 1);
        if (SeasonCalendar.christmasGreetingDue(local, 0)) throw new AssertionError("December 26");
        local.set(2027, Calendar.DECEMBER, 25);
        if (!SeasonCalendar.christmasGreetingDue(local, 2026)) throw new AssertionError("Next Christmas");
        local.set(2027, Calendar.NOVEMBER, 25);
        if (SeasonCalendar.christmasGreetingDue(local, 0)) throw new AssertionError("Wrong month");
    }

    private static void assertWinterBackdrop(boolean expected, int year, int month, int day) {
        Calendar calendar = new GregorianCalendar(year, month, day);
        if (SeasonCalendar.winterBackdropActive(calendar) != expected) {
            throw new AssertionError("unexpected winter backdrop state on " + calendar.getTime());
        }
    }

    private static void assertSeason(String label, int expected, int profile,
            int year, int month, int day) {
        assertSeason(label, expected, profile, year, month, day, -1);
    }

    private static void assertSeason(String label, int expected, int profile,
            int year, int month, int day, int selected) {
        Calendar calendar = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        calendar.clear();
        calendar.set(year, month - 1, day);
        int actual = SeasonCalendar.resolve(selected, profile, calendar);
        if (actual != expected) {
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
        }
    }
}
