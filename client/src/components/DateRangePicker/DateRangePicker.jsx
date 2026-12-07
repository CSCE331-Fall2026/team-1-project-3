//file is for creating the date pickers for manager graphs; adapted from react-aria-components library

import {
  DateRangePicker as AriaDateRangePicker, DateInput, DateSegment, Group, Label, Button, Popover, RangeCalendar, CalendarGrid, CalendarCell, Heading
} from "react-aria-components";
import "./DateRangePicker.css";

export function DateRangePicker({ label, ...props }) {
  return (
    <AriaDateRangePicker {...props}>
      <Label>{label}</Label>
      <Group className="dateRangeGroup">
        <div className="dateFields">
          <DateInput slot="start" aria-label="Start date">
            {(segment) => (
              <DateSegment segment={segment} 
              aria-label={
                segment.type === "month" ? "Start date month" :
                segment.type === "day" ? "Start date day" :
                segment.type === "year" ? "Start date year" :
                undefined
              }/>
            )}
          </DateInput>

          <span aria-hidden="true">-</span>

          <DateInput slot="end" aria-label="End date">
            {(segment) => (
              <DateSegment segment={segment} 
              aria-label={
                segment.type === "month" ? "End date month" :
                segment.type === "day" ? "End date day" :
                segment.type === "year" ? "End date year" :
                undefined
              }/>
            )}
          </DateInput>
          
        </div>

        <Button className="calendarButton">📅</Button>
      </Group>

      <Popover className="dateRangePopover">
        <RangeCalendar>
          <header className="calendarHeader">
            <Button slot="previous">◀</Button>
            <Heading />
            <Button slot="next">▶</Button>
          </header>

          <CalendarGrid>
            {(date) => (
              <CalendarCell date={date} />
            )}
          </CalendarGrid>
        </RangeCalendar>
      </Popover>
    </AriaDateRangePicker>
  );
}
