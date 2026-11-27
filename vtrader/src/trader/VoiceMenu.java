package trader;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.swing.JFrame;
import javax.swing.JTextField;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONArray;
import org.ta4j.core.BarSeries;
import org.ta4j.core.BaseBar;
import org.ta4j.core.BaseBarSeries;
import org.ta4j.core.indicators.adx.ADXIndicator;
import org.ta4j.core.indicators.adx.MinusDIIndicator;
import org.ta4j.core.indicators.adx.PlusDIIndicator;

import com.dukascopy.api.Filter;
import com.dukascopy.api.IBar;
import com.dukascopy.api.ICurrency;
import com.dukascopy.api.IEngine.OrderCommand;
import com.dukascopy.api.IHistory;
import com.dukascopy.api.IMessage;
import com.dukascopy.api.IOrder;
import com.dukascopy.api.IReportPosition;
import com.dukascopy.api.ITick;
import com.dukascopy.api.Instrument;
import com.dukascopy.api.JFException;
import com.dukascopy.api.OfferSide;
import com.dukascopy.api.Period;
import com.github.psambit9791.jdsp.signal.peaks.FindPeak;
import com.github.psambit9791.jdsp.signal.peaks.Peak;


class VoiceMenu  implements APICallback{
	private static final int TYPE_NONE = 0;
	private static final int TYPE_BUY = 1;
	private static final int TYPE_SELL = 2;
	private static final int TYPE_HEDGE = 3;
	// how many daily candles F7 browses back over. The weekend filter drops days the market was
	// shut, so these are trading days: 60 of them is about three months, not two.
	private static final int MAX_DAYS_BACK = 60;
	private static final int MAX_RISK_PERCENT = 200; // upper bound of the key 6 balance-usage percent
	// F10 profit guarantee. Percentages follow the convention used everywhere else in this class:
	// distance = price * percent / 100 / leverage.
	private static final int GUARANTEE_INSTANT = 0;
	private static final int GUARANTEE_CONDITIONAL = 1;
	private static final int GUARANTEE_REVERSE = 2; // third F10 menu choice: arm/remove the reverse guard
	// default trailing-stop distance (key 7, global for every instrument - see the gsp field below)
	private static final double GUARANTEE_SL_PERCENT = 2;
	private static final double GUARANTEE_TP_PERCENT = 50;
	private static final long GUARANTEE_RETRY_MS = 5000; // pause after the broker refuses a stop
	// Reverse guard, the F10 menu's third choice, same percent convention as above. Defaults for the
	// key-8/key-9 adjustable trigger and lock percents, global for every instrument (rtp/rlp below).
	private static final double REVERSE_TRIGGER_PERCENT = 5; // adverse move that opens the reverse position
	private static final double REVERSE_LOCK_PERCENT = 50; // stop and target both sides get once hedged

	private static VoiceMenu instance;

	private List<MyInstrument> instruments ;
	private int selectedInstrument = 0;
	private String op = "instrument";
	private int openType = TYPE_NONE;
	boolean isDirectionSelected;
	private ITick initTick; // last tick before user presses F1
	private double openPrice;
	private int idx = 0;
	private int dayOffset = 0; // trading days back from the most recent one, used by F7 day browsing
	private DayStats currentDayStats; // stats for the day currently selected under F7
	private List<IBar> dayBars; // daily candles behind F7, oldest first; loaded once per F7 press
	private Instrument dayBarsInstrument; // the instrument dayBars was loaded for
	private boolean shiftDown = false; // tracked manually: modifier bit on arrow-key events is unreliable on some setups
	private boolean shiftUsedAsModifier = false; // true once Shift was combined with another key, to distinguish a plain Shift tap from Shift+arrow
	private int rate = 25; // speech rate
	// F10 menu percentages (keys 7/8/9), global for every instrument rather than set separately per one
	private double gsp = GUARANTEE_SL_PERCENT; // profit guarantee trailing-stop percent
	private double rtp = REVERSE_TRIGGER_PERCENT; // reverse guard trigger percent
	private double rlp = REVERSE_LOCK_PERCENT; // reverse guard lock percent

	// F4 stop loss / take profit update: target price selection state
	private IOrder pendingUpdateOrder; // order selected via F2, targeted by F4
	private ITick updateInitTick; // tick captured at F4 press; fixed baseline for target stepping
	private int updateTargetLevel = 0; // 0 = "Now" (immediate); >0 = ask + level*step; <0 = bid + level*step
	private double updateTargetPrice; // computed target price when updateTargetLevel != 0

	// armed conditional SL/TP updates, one per order, watched against live ticks in checkPendingConditionalUpdate
	private List<PendingConditionalUpdate> pendingConditionalUpdates = new ArrayList<>();

	// F10 profit guarantee: trailing stops armed on open positions, advanced in checkProfitGuarantees.
	// Copy-on-write because the key handler adds from the event thread while onTick iterates.
	private IOrder pendingGuaranteeOrder; // order selected via F2, targeted by F10's 3-choice menu
	private int guaranteeChoice = GUARANTEE_INSTANT;
	private final List<ProfitGuarantee> profitGuarantees = new CopyOnWriteArrayList<>();

	// reverse guards, the F10 menu's third choice (GUARANTEE_REVERSE), advanced in checkReverseGuards
	private final List<ReverseGuard> reverseGuards = new CopyOnWriteArrayList<>();
	private List<IOrder> openOrders;
	private List<IReportPosition>  closedOrders = new ArrayList<IReportPosition>();
	private List<String> textList = new ArrayList<String>();
	// full-precision counterpart of textList, spoken when a nav key is pressed with shift held
	private List<String> textListFull = new ArrayList<String>();

	class CloseOrderTask implements Callable<Boolean> {
		IOrder order;

		public CloseOrderTask(IOrder order) {
			this.order = order;
		}

		@Override
		public Boolean call(){
			try {
				order.close();
				speak("Closing position");
				return true;
			} catch (JFException e) {
				speak("Error");
				e.printStackTrace();
				return false;
			}
		}
	}

	class PendingConditionalUpdate {
		final IOrder order;
		final double targetPrice;
		final boolean above; // true: trigger when ask rises to target; false: trigger when bid falls to target

		PendingConditionalUpdate(IOrder order, double targetPrice, boolean above) {
			this.order = order;
			this.targetPrice = targetPrice;
			this.above = above;
		}
	}

	class ReverseGuard {
		final IOrder original;
		final double threshold; // adverse price distance from the open price that fires the guard
		final double originalStopDistance; // the stop distance the position had before the reverse guard, halved later
		// lock percent (key 9), snapshotted at arm time: both sides' stop and target once hedged.
		// A later key-9 change does not reach an already-armed guard, the same as the trigger above.
		final double lockPercent;
		// trigger percent (key 8), snapshotted the same way - also sizes the hedge, in ReverseTask.
		final double triggerPercent;
		IOrder reverse; // the opposite position, once it exists
		volatile boolean hedged; // the reverse position was opened; the guard never fires again
		volatile boolean firing; // an order submission or modification is with the broker

		ReverseGuard(IOrder original, double threshold, double originalStopDistance, double lockPercent, double triggerPercent) {
			this.original = original;
			this.threshold = threshold;
			this.originalStopDistance = originalStopDistance;
			this.lockPercent = lockPercent;
			this.triggerPercent = triggerPercent;
		}
	}

	// opens the opposite position and pushes both sides' stop and target out to guard.lockPercent of
	// the price at this moment. The reverse goes in first: if it cannot be opened the original is
	// left exactly as it was, rather than sitting on a locked-in stop with nothing hedging it.
	class ReverseTask implements Callable<Boolean> {
		final ReverseGuard guard;
		final ITick tick;

		ReverseTask(ReverseGuard guard, ITick tick) {
			this.guard = guard;
			this.tick = tick;
		}

		@Override
		public Boolean call() {
			IOrder original = guard.original;
			Instrument instrument = original.getInstrument();
			String label = original.getLabel();
			try {
				double price = original.isLong() ? tick.getBid() : tick.getAsk();
				double distance = price * guard.lockPercent / 100.0 / instrument.getLeverageUse();
				double pip = instrument.getPipValue();
				boolean reverseLong = !original.isLong();
				double reverseAmount = computeReverseAmount(original, guard.triggerPercent);
				if (reverseAmount <= 0) {
					reverseGuards.remove(guard);
					speak("The reverse position for " + label + " would be zero at this trigger percent. Nothing was changed.");
					return false;
				}

				try {
					double slippage = price * 0.0002 / pip;
					guard.reverse = MyStrategy.getContext().getEngine().submitOrder(
							label + "R",
							instrument,
							reverseLong ? OrderCommand.BUY : OrderCommand.SELL,
							reverseAmount,
							0,
							slippage,
							roundToPip(reverseLong ? price - distance : price + distance, pip),
							roundToPip(reverseLong ? price + distance : price - distance, pip),
							0,
							""
							);
				} catch (JFException e) {
					e.printStackTrace();
					reverseGuards.remove(guard);
					speak("Could not open the reverse position for " + label + ". Nothing was changed.");
					return false;
				}
				// from here the guard has done its one job, whatever the modifications below do
				guard.hedged = true;

				double take = roundToPip(original.isLong() ? price + distance : price - distance, pip);
				double stop = roundToPip(original.isLong() ? price - distance : price + distance, pip);
				boolean ok = true;
				// target first: it is the one that could close the original at a price we no longer want
				try {
					original.setTakeProfitPrice(take);
				} catch (JFException e) {
					e.printStackTrace();
					ok = false;
				}
				MyUtils.sleep(2000); // a second modification sent too soon is refused
				try {
					original.setStopLossPrice(stop);
				} catch (JFException e) {
					e.printStackTrace();
					ok = false;
				}
				if (ok)
					speak(String.format("Reverse position opened against %s. Both sides at %s and %s.",
							label, formatPrice(stop), formatPrice(take)));
				else
					speak("Reverse position opened against " + label
							+ ", but its own stop and target could not be moved. Check them by hand.");
				return ok;
			} finally {
				guard.firing = false;
			}
		}
	}

	// one side is gone: the survivor's stop goes half the original position's own stop distance away
	// from the price the other side closed at
	class ReverseAdjustTask implements Callable<Boolean> {
		final ReverseGuard guard;
		final IOrder survivor;
		final double basePrice;

		ReverseAdjustTask(ReverseGuard guard, IOrder survivor, double basePrice) {
			this.guard = guard;
			this.survivor = survivor;
			this.basePrice = basePrice;
		}

		@Override
		public Boolean call() {
			try {
				if (guard.originalStopDistance <= 0) {
					speak("One side closed, but the original position had no stop loss to halve. The stop of "
							+ survivor.getLabel() + " is unchanged.");
					return false;
				}
				double half = guard.originalStopDistance / 2;
				double pip = survivor.getInstrument().getPipValue();
				double stop = roundToPip(survivor.isLong() ? basePrice - half : basePrice + half, pip);
				try {
					survivor.setStopLossPrice(stop);
				} catch (JFException e) {
					e.printStackTrace();
					speak("Could not set the stop loss of " + survivor.getLabel() + ". Set it by hand.");
					return false;
				}
				speak(String.format("One side closed. Stop loss of %s set to %s.",
						survivor.getLabel(), formatPrice(stop)));
				return true;
			} finally {
				// once only, whether or not the broker took it
				guard.firing = false;
				reverseGuards.remove(guard);
			}
		}
	}

	class ProfitGuarantee {
		final IOrder order;
		double triggerPrice;   // conditional mode: price the order's take profit was set to
		boolean trailing;      // false while a conditional guarantee still waits for its trigger
		double stopPrice;      // last stop we asked the broker for; only ever tightens
		// trailing-stop distance, percent, snapshotted from the instrument's key-7 setting when this
		// guard was armed (or re-armed). Later key-7 changes do not reach an already-armed guard -
		// only re-arming it does, by replacing this field in place.
		double slPercent;
		volatile boolean inFlight; // a modification is with the broker; do not send another
		volatile boolean rejected; // a rejection was already announced for this streak
		volatile boolean stopFailed; // last stop was refused; retry even when it looks no better
		volatile long retryAfter; // do not send another modification before this time

		ProfitGuarantee(IOrder order, boolean conditional, double triggerPrice, double slPercent) {
			this.order = order;
			this.trailing = !conditional;
			this.triggerPrice = triggerPrice;
			this.slPercent = slPercent;
		}
	}

	// sets the stop loss and/or take profit of a guarded order. NaN means "leave this one alone".
	class GuaranteeTask implements Callable<Boolean> {
		final ProfitGuarantee guarantee;
		final double stop;
		final double takeProfit;

		GuaranteeTask(ProfitGuarantee guarantee, double stop, double takeProfit) {
			this.guarantee = guarantee;
			this.stop = stop;
			this.takeProfit = takeProfit;
		}

		@Override
		public Boolean call() {
			boolean ok = true;
			String label = guarantee.order.getLabel();
			try {
				// the take profit moves first. While it still sits at the user's price the broker can
				// close the position there, and the guarantee would never get to trail - so it must not
				// be skipped just because the stop was refused.
				if (!Double.isNaN(takeProfit)) {
					try {
						guarantee.order.setTakeProfitPrice(takeProfit);
					} catch (JFException e) {
						e.printStackTrace();
						ok = false;
						speak("Could not move the take profit on " + label
								+ ". The position can still close at its old target.");
					}
					if (!Double.isNaN(stop))
						MyUtils.sleep(2000); // a second modification sent too soon is refused
				}
				if (!Double.isNaN(stop)) {
					try {
						guarantee.order.setStopLossPrice(stop);
						guarantee.stopFailed = false;
						guarantee.rejected = false;
					} catch (JFException e) {
						e.printStackTrace();
						ok = false;
						// 2% can fall inside the broker's minimum stop distance. stopPrice now holds a
						// level the broker never accepted, so the usual "is this tighter" test would
						// block every retry - stopFailed forces one, and retryAfter paces it.
						guarantee.stopFailed = true;
						guarantee.retryAfter = System.currentTimeMillis() + GUARANTEE_RETRY_MS;
						if (!guarantee.rejected) {
							guarantee.rejected = true;
							speak("Broker refused the stop loss on " + label
									+ ". The guarantee is not protecting yet. Set a stop loss by hand.");
						}
					}
				}
				return ok;
			} finally {
				guarantee.inFlight = false;
			}
		}
	}

	class UpdateOrderTask implements Callable<Boolean> {
		IOrder order;

		public UpdateOrderTask(IOrder order) {
			this.order = order;
		}

		@Override
		public Boolean call(){
			ITick lastTick = null; 
			try {
				lastTick = MyStrategy.getContext().getHistory().getLastTick(order.getInstrument());
			}catch (Exception e) {
				e.printStackTrace();
				Main.speak("Error");
				return false;
			}

			// the percentages belong to the order's own instrument, not to whatever key 1 happens
			// to point at - the two differ as soon as a position on another instrument is picked
			MyInstrument mi = findMyInstrument(order.getInstrument());
			if (mi == null) {
				speak("No settings for " + order.getInstrument().getName());
				return false;
			}
			double leverage = order.getInstrument().getLeverageUse();
			double sl = lastTick.getAsk() * mi.slp / 100.0 / leverage;
			double tp = lastTick.getAsk() * mi.tpp / 100.0 / leverage;
			
			double slp;
			double tpp;

			if (order.isLong()) {
				slp = lastTick.getAsk() - sl;
				tpp = lastTick.getBid() +  tp;
			} 
			else {
				slp = lastTick.getBid() + sl;
				tpp = lastTick.getAsk() - tp;
			}
			double pip = order.getInstrument().getPipValue();
			slp = Math.round(slp /pip)*pip;
			tpp = Math.round(tpp /pip)*pip;
			speak("Updating SL and TP");
			try {
				order.setStopLossPrice(slp);
				MyUtils.sleep(2000);
				order.setTakeProfitPrice(tpp);
				return true;
			} catch (JFException e) {
				e.printStackTrace();
				speak("Error");
				return false;
			}

		}
	}






	// F8: pulls the last 12 hours of ticks for one instrument and finds its peaks and troughs.
	// IHistory.getTicks blocks until all of it is loaded from the server, and 12 hours of raw ticks
	// can be a lot of data - run off the event thread, like the other broker calls in this class, so
	// the UI does not freeze while it waits. The instrument is captured at submit time rather than
	// read again from selectedInstrument in here, since that could change while this is in flight.
	class ReportPeaksTask implements Callable<Boolean> {
		final MyInstrument mi;

		ReportPeaksTask(MyInstrument mi) {
			this.mi = mi;
		}

		@Override
		public Boolean call() {
			ITick lastTick;
			List<ITick> ticks;
			try {
				lastTick = MyStrategy.getContext().getHistory().getLastTick(mi.getInstrument());
				ticks = MyStrategy.getContext().getHistory().getTicks(
						mi.getInstrument(),
						lastTick.getTime() -12*3600*1000, lastTick.getTime());
			} catch (JFException e) {
				e.printStackTrace();
				speak("Error");
				op = "";
				return false;
			}
			// convert to price time serrie
			double[] signal = new double[ticks.size()];
			for (int i=0; i<ticks.size(); i++)
				signal[i] = (ticks.get(i).getBid() + ticks.get(i).getAsk()) / 2;

			// find peaks
			FindPeak fp = new FindPeak(signal);

			Peak out = fp.detectPeaks();
			int[] peaks = out.filterByProminence(lastTick.getBid() * 0.0010, 1000000.0);

			Peak out2 = fp.detectTroughs();
			int[] troughs = out2.filterByProminence(lastTick.getBid() * 0.0010, 1000000.0);

			double pip = mi.instrument.getPipValue();

			// combine them. Both maps are keyed by the same tick times, so the two lists stay
			// index-aligned: plain cursor speaks the short price, shift speaks the full one.
			Map<Long, String> all = new TreeMap<>();
			Map<Long, String> allFull = new TreeMap<>();
			for (int i: peaks) {
				signal[i]  = Math.round(signal[i]/pip)*pip;
				// remove trailing zeros which sometime apears
				signal[i]   = Math.round(signal[i] * 1000000) / 1000000.0;

				long time = ticks.get(i).getTime();
				all.put(time, String.format(
						"Max: %s. at %s",
						formatPrice(signal[i], true, mi),
						MyUtils.formatTime(time)
						));
				allFull.put(time, String.format(
						"Max: %s. at %s",
						formatPeakPriceLong(signal[i]),
						MyUtils.formatTime(time)
						));
			}

			for (int i: troughs) {
				signal[i]  = Math.round(signal[i]/pip)*pip;
				// remove trailing zeros which sometime apears
				signal[i]   = Math.round(signal[i] * 1000000) / 1000000.0;

				long time = ticks.get(i).getTime();
				all.put(time, String.format(
						"Min: %s. at %s",
						formatPrice(signal[i], true, mi),
						MyUtils.formatTime(time)
						));
				allFull.put(time, String.format(
						"Min: %s. at %s",
						formatPeakPriceLong(signal[i]),
						MyUtils.formatTime(time)
						));
			}

			textList = new ArrayList<String>(all.values());
			textListFull = new ArrayList<String>(allFull.values());
			op = "text_list";
			idx = textList.size() - 1;
			speak("Peaks ready");
			return true;
		}
	}

	public VoiceMenu() {
		instance = this;
		SineWaveGenerator generator = new SineWaveGenerator();
		//generator.play();
		MyInstrument.load();
		instruments = new ArrayList<>(MyInstrument.getInstruments().values());
		for (int i=0; i<instruments.size(); i++) {
			System.out.println(instruments.get(i).name);
		}
	}
	private String formatPrice(double price) {
		return formatPrice(price, false, null);
	}
	private String formatPrice(double price, boolean shorter, MyInstrument instrument) {
		int skipDigits = 2;
		int digits = 3;
		if (instrument != null) {
			if (instrument.dName.equals("USA500.IDX/USD"))
				skipDigits = 1;
		}
		String s;
		
		if (shorter) {
			s = String.valueOf(price + 0.0000001);
			// keep only digits
			s = s.replaceFirst("\\D", "");
			String re = String.format("^(\\d{%d})(\\d{%d}).*", skipDigits, digits);
			s = s.replaceFirst(re, "$2");
			// add space
			s = s.replaceFirst("^(\\d*)(\\d{2})$", "$1 $2");
			s = s.replaceFirst("^(\\d*)(\\d{2})\\.", "$1 $2.");
		}
		else {
			s = String.valueOf(price);
			//s = s.replaceFirst("(\\d)(\\d\\d\\d)\\.", "$1, $2.");
		}
		
		return s;
	}
	private String del_formatPrice(double price, boolean shorter) {

		// scale the price to a higher range if necessary
		if (shorter) {
			if (price < 50)
				price *= 10000;
			else if (price < 500)
				price *= 100;
		}
		
		String s;
		
		if (shorter) { 
			//s = s.replaceFirst(".*(\\d)(\\d\\d)\\.(\\d)(\\d).*", "$1 $2 dot $3");
			s = String.valueOf(price + 0.00001);
			s = s.replaceFirst(".*(\\d)(\\d{2})\\.(\\d)(\\d).*", "$1 $2 dot $3");
		}
		else {
			s = String.valueOf(price);
			s = s.replaceFirst("(\\d)(\\d\\d\\d)\\.", "$1, $2.");
		}
		// is it a round number?
		s = s.replaceFirst("\\.0+$", "");
		return s;
	}
	private double increasePrice(double price, int speed) {
		long p = Math.round(price * 1e10);
		int m = (int) Math.ceil(Math.log10(p))-2;
		if (Math.round(Math.log10(p)) == Math.log10(p) && speed > 0)
			m += 1;
		long d = (long)Math.pow(10, m);
		p += d * speed;

		p = Math.round(p / d) * d;

		return p / 1e10;
	}
	// the MyInstrument holding the configured slp/tpp/quantity for a traded instrument
	private MyInstrument findMyInstrument(Instrument instrument) {
		for (MyInstrument mi : instruments)
			if (instrument.equals(mi.instrument))
				return mi;
		return null;
	}
	private ReverseGuard findReverseGuard(String orderLabel) {
		for (ReverseGuard g : reverseGuards)
			if (g.original.getLabel().equals(orderLabel))
				return g;
		return null;
	}
	private ITick getLastTick(Instrument instrument) {
		if (MyStrategy.getContext() == null) {
			speak("Please wait.");
			return null;
		}

		IHistory history = MyStrategy.getContext().getHistory();
		ITick tick = null;
		try {
			tick = history.getLastTick(instrument);
			} catch (JFException e) {
			speak("Error getting price");
		}
		return tick;
	}
	private double getPrice(Instrument instrument, boolean bid) {
		ITick tick = getLastTick(instrument);
		if (bid)
			return tick.getBid();
		else
			return tick.getAsk();
	}
	private int getLabelId() {
		File file = new File(Main.baseDir, "my_config" + Main.separator + "last_label_id.txt");
		int id = Integer.parseInt(MyUtils.fileGetContents(file));
		id += 1;
		MyUtils.filePutContents(file, id + "");
		return id;
	}
	private void speak(String text) {
		Main.speak(text, rate);
	}
	public void start() {
		speak("Connecting, please wait.");
		JFrame frame = new JFrame("Voice Trader");
		frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
		frame.setSize(300, 100);

		// Create a text field to capture focus
		JTextField textField = new JTextField();
		textField.setEditable(false);
		frame.add(textField);

		// Add a KeyListener to the text field
		textField.addKeyListener(new KeyAdapter() {
			@Override
			public void keyReleased(KeyEvent e) {
				if (e.getKeyCode() == KeyEvent.VK_SHIFT) {
					shiftDown = false;
					// a plain tap of Shift (not combined with another key) switches to messages, as before
					if (!shiftUsedAsModifier) {
						op = "messages";
						idx = MyStrategy.messages.size() - 1;
						reportMessage();
					}
					shiftUsedAsModifier = false;
				}
			}
			@Override
			public void keyPressed(KeyEvent e) {
				//public void keyReleased(KeyEvent e) {
				switch(e.getKeyCode()) {
				case  KeyEvent.VK_UP:
				case  KeyEvent.VK_DOWN:
				case  KeyEvent.VK_PAGE_UP:
				case  KeyEvent.VK_PAGE_DOWN:
				case  KeyEvent.VK_HOME:
				case  KeyEvent.VK_END: {
					// shift held while navigating means "announce the full price instead of the short one"
					boolean shift = shiftDown || e.isShiftDown();
					if (shift)
						shiftUsedAsModifier = true;
					int step;
					switch (e.getKeyCode()) {
					case KeyEvent.VK_UP:        step = 1; break;
					case KeyEvent.VK_DOWN:      step = -1; break;
					case KeyEvent.VK_PAGE_UP:   step = 10; break;
					case KeyEvent.VK_PAGE_DOWN: step = -10; break;
					case KeyEvent.VK_HOME:      step = 1000000000; break;
					default:                    step = -1000000000; break;
					}
					processCursor(step, shift);
					break;
				}
				case  KeyEvent.VK_1:
					// instrument selection
					op = "instrument";
					reportInstrument();
					break;
				case  KeyEvent.VK_2:
					reportPrice(TYPE_SELL, false, instruments.get(selectedInstrument));
					break;
				case  KeyEvent.VK_LEFT:
					if (op.equals("open") && !isDirectionSelected) {
						boolean shift = shiftDown || e.isShiftDown();
						if (shift)
							shiftUsedAsModifier = true;
						adjustOpenPrice(-1, !shift);
					}
					else if (op.equals("days")) {
						boolean shift = shiftDown || e.isShiftDown();
						if (shift)
							shiftUsedAsModifier = true;
						speakDayMin(!shift);
					}
					else if (op.equals("update_sl_tp")) {
						boolean shift = shiftDown || e.isShiftDown();
						if (shift)
							shiftUsedAsModifier = true;
						adjustUpdateTarget(-1, !shift);
					}
					else {
						boolean shift = shiftDown || e.isShiftDown();
						if (shift)
							shiftUsedAsModifier = true;
						reportPrice(TYPE_SELL, !shift, instruments.get(selectedInstrument));
					}
					break;
				case  KeyEvent.VK_RIGHT:
					if (op.equals("open") && !isDirectionSelected) {
						boolean shift = shiftDown || e.isShiftDown();
						if (shift)
							shiftUsedAsModifier = true;
						adjustOpenPrice(1, !shift);
					}
					else if (op.equals("days")) {
						boolean shift = shiftDown || e.isShiftDown();
						if (shift)
							shiftUsedAsModifier = true;
						speakDayMax(!shift);
					}
					else if (op.equals("update_sl_tp")) {
						boolean shift = shiftDown || e.isShiftDown();
						if (shift)
							shiftUsedAsModifier = true;
						adjustUpdateTarget(1, !shift);
					}
					else {
						boolean shift = shiftDown || e.isShiftDown();
						if (shift)
							shiftUsedAsModifier = true;
						reportPrice(TYPE_BUY, !shift, instruments.get(selectedInstrument));
					}
					break;
				case  KeyEvent.VK_3: {
					boolean shift = shiftDown || e.isShiftDown();
					if (shift) {
						shiftUsedAsModifier = true;
						reportPotential(true);
					}
					else {
						op = "slp";
						reportSLP();
					}
					break;
				}
				case  KeyEvent.VK_4: {
					boolean shift = shiftDown || e.isShiftDown();
					if (shift) {
						shiftUsedAsModifier = true;
						reportPotential(false);
					}
					else {
						op = "tpp";
						reportTPP();
					}
					break;
				}
				case  KeyEvent.VK_5:
					op = "quantity";
					reportQuantity();
					break;
				case  KeyEvent.VK_6:
					op = "risk";
					reportRisk();
					break;
				case  KeyEvent.VK_7:
					op = "gsp";
					reportGSP();
					break;
				case  KeyEvent.VK_8:
					op = "rtp";
					reportRTP();
					break;
				case  KeyEvent.VK_9:
					op = "rlp";
					reportRLP();
					break;
				case  KeyEvent.VK_F2:
					reportOpenOrders();
					break;
				case  KeyEvent.VK_F3:
					if (op.equals("open_orders")) {
						if (openOrders.isEmpty()) {
							speak("No open positions");
							break;
						}
						op = "close_order";
						IOrder order = openOrders.get(idx);
						speak(String.format(
								"Close %s order %s with profit: %s? Press space to confirm.",
								(order.isLong()) ? "buy" : "sell",
										order.getLabel(),
										formatPrice(order.getProfitLossInAccountCurrency())
								));
					}
					break;
				case  KeyEvent.VK_F4:
					if (op.equals("open_orders")) {
						if (openOrders.isEmpty()) {
							speak("No open positions");
							break;
						}
						op = "update_sl_tp";
						IOrder order = openOrders.get(idx);
						pendingUpdateOrder = order;
						updateInitTick = getLastTick(order.getInstrument());
						updateTargetLevel = 0;
						speak(String.format(
								"Update stop loss and take profit of %s order %s, to: %s%%, and %s%%? Press enter to confirm now, or use left and right to set a target price.",
								(order.isLong()) ? "buy" : "sell",
										order.getLabel(),
										formatPrice(instruments.get(selectedInstrument).slp),
										formatPrice(instruments.get(selectedInstrument).tpp)
								));
					}
					break;
				case  KeyEvent.VK_Q:
					reportClosedOrders();
					break;
				case  KeyEvent.VK_W:
					reportAccount();
					break;
				case  KeyEvent.VK_F1:
					op = "open";
					openType = TYPE_NONE;
					initTick = getLastTick(instruments.get(selectedInstrument).getInstrument());
					openPrice = (initTick.getAsk() + initTick.getBid()) /2;
					isDirectionSelected = false;
					
					speak("Open new position");
					break;
				case  KeyEvent.VK_SHIFT:
					shiftDown = true;
					break;
				case  KeyEvent.VK_CAPS_LOCK:
					processRate();
					break;
				case  KeyEvent.VK_SPACE:
				case  KeyEvent.VK_ENTER:
					processConfirm();
					op = "";
					break;
				case  KeyEvent.VK_A:
					op = "voice";
					speak("Voice");
					break;
				case  KeyEvent.VK_ESCAPE:
					op = "";
					speak("Cancelled");
					break;
				case  KeyEvent.VK_CONTROL:
					speak("");
					break;
				case  KeyEvent.VK_F5:
					reportHistory(Period.FIVE_MINS);
					break;
				case  KeyEvent.VK_F6:
					reportHistory(Period.ONE_HOUR);
					break;
				case  KeyEvent.VK_F7:
					if (MyStrategy.getContext() == null) {
						speak("Please wait");
						break;
					}
					op = "days";
					dayOffset = 0;
					// a day may have passed, and today's candle is still growing, so start over
					dayBars = null;
					dayBarsInstrument = null;
					// spoken over the one history call this costs; the day itself cuts it off
					speak("Days, loading");
					reportDay();
					break;
				case  KeyEvent.VK_F8:
					reportPeaks();
					break;
				case  KeyEvent.VK_F9:
					if (op.equals("open")) {
						openType = TYPE_HEDGE;
						isDirectionSelected = false;
						speak("Hedging mode");
					}
					break;
				case  KeyEvent.VK_F10: {
					boolean shift = shiftDown || e.isShiftDown();
					if (shift)
						shiftUsedAsModifier = true;
					if (!op.equals("open_orders")) {
						speak("Select a position first, by pressing F2.");
						break;
					}
					if (openOrders.isEmpty()) {
						speak("No open positions");
						break;
					}
					// one menu, three choices, cycled with up/down: instant guarantee, conditional
					// guarantee, or the reverse guard that used to be Shift+F10's own separate action
					op = "guarantee";
					pendingGuaranteeOrder = openOrders.get(idx);
					guaranteeChoice = GUARANTEE_INSTANT;
					// one speak() per announcement: each call cuts the previous one off
					speak(String.format(
							"Profit guarantee for %s order %s. Use up and down to choose. %s",
							pendingGuaranteeOrder.isLong() ? "buy" : "sell",
							pendingGuaranteeOrder.getLabel(),
							guaranteeChoiceText()
							));
					break;
				}
				case  KeyEvent.VK_F12:
					speak(MyUtils.formatTime(System.currentTimeMillis()));
					break;
				}
			}
		});

		frame.setVisible(true);

	}
	private void processCursor(int direction, boolean shift) {
		// instrument sellection
		if (op.equals("instrument")) {
			selectedInstrument += direction;
			if (selectedInstrument  >= instruments.size())
				selectedInstrument  = instruments.size()-1;
			if (selectedInstrument  < 0)
				selectedInstrument  = 0;
			reportInstrument();
		}
		else if (op.equals("slp")) {
			double slp = instruments.get(selectedInstrument).slp;
			double x = slp + direction / 10.0;
			if (x < 5)
				direction *= 2;
			else
				direction *= 5;
			if (x >= 10)
				direction *= 2;
			slp = Math.round(slp*10 + direction) / 10.0;
			slp = Math.max(1, Math.min(100, slp));
			instruments.get(selectedInstrument).slp  = slp;
			
			speak(formatPrice(instruments.get(selectedInstrument).slp));
		}
		else if (op.equals("tpp")) {
			double tpp = instruments.get(selectedInstrument).tpp;
			double x = tpp + direction / 10.0;
			if (x < 5)
				direction *= 2;
			else
				direction *= 5;
			if (x >= 10)
				direction *= 2;
			tpp = Math.round(tpp*10 + direction) / 10.0;
			tpp = Math.max(1, Math.min(100, tpp));
			instruments.get(selectedInstrument).tpp  = tpp;

			speak(formatPrice(instruments.get(selectedInstrument).tpp));

		}
		else if (op.equals("gsp")) {
			// F10 profit guarantee trailing-stop distance, global for every instrument. Only takes
			// effect on the next guarantee armed - an already-armed guard keeps trailing at the
			// percent it was armed with, snapshotted on the ProfitGuarantee itself.
			double x = gsp + direction / 10.0;
			if (x < 5)
				direction *= 2;
			else
				direction *= 5;
			if (x >= 10)
				direction *= 2;
			gsp = Math.round(gsp*10 + direction) / 10.0;
			gsp = Math.max(1, Math.min(100, gsp));

			speak(formatPrice(gsp));
		}
		else if (op.equals("rtp")) {
			// reverse guard trigger percent, global for every instrument. Only takes effect on the
			// next guard armed - an already-armed guard keeps the threshold it was armed with.
			double x = rtp + direction / 10.0;
			if (x < 5)
				direction *= 2;
			else
				direction *= 5;
			if (x >= 10)
				direction *= 2;
			rtp = Math.round(rtp*10 + direction) / 10.0;
			rtp = Math.max(1, Math.min(100, rtp));

			speak(formatPrice(rtp));
		}
		else if (op.equals("rlp")) {
			// reverse guard lock percent, both sides' stop/target once hedged, global for every
			// instrument. Only takes effect on the next guard armed, same as the trigger percent above.
			double x = rlp + direction / 10.0;
			if (x < 5)
				direction *= 2;
			else
				direction *= 5;
			if (x >= 10)
				direction *= 2;
			rlp = Math.round(rlp*10 + direction) / 10.0;
			rlp = Math.max(1, Math.min(100, rlp));

			speak(formatPrice(rlp));
		}
		else if (op.equals("quantity")) {
			MyInstrument instrument = instruments.get(selectedInstrument);
			if (instrument.quantity  < 10)
				direction *= 10;
			instrument.quantity = (int)increasePrice(instrument.quantity, direction);
			if (instrument.quantity < 1)
				instrument.quantity = 1;
			// keep the risk percent in sync with the manually-adjusted quantity, when price data is available
			if (MyStrategy.getContext() != null) {
				ITick tick = getLastTick(instrument.getInstrument());
				double leverage = instrument.instrument.getLeverageUse();
				if (tick != null && leverage > 0) {
					double rate = baseCurrencyRate(instrument, tick.getAsk());
					if (rate > 0)
						instrument.percent = computeRiskPercent(instrument, rate, leverage);
				}
			}
			speak(String.format("%d", instrument.quantity));
		}
		else if (op.equals("risk")) {
			if (MyStrategy.getContext() == null) {
				speak("Please wait.");
			}
			else {
				MyInstrument instrument = instruments.get(selectedInstrument);
				ITick tick = getLastTick(instrument.getInstrument());
				double leverage = instrument.instrument.getLeverageUse();
				if (tick == null || leverage <= 0) {
					speak("Please wait.");
				}
				else {
					double baseRate = baseCurrencyRate(instrument, tick.getAsk());
					if (baseRate <= 0) {
						speak("Please wait.");
						return;
					}
					// percent is stored directly on the instrument now, not re-derived from quantity
					// each time - that round trip used to get stuck on high-priced instruments where
					// rounding quantity to an int couldn't tell two nearby percents apart.
					if (instrument.percent < 0)
						instrument.percent = computeRiskPercent(instrument, baseRate, leverage);
					int percent = instrument.percent + direction;
					percent = Math.max(5, Math.min(MAX_RISK_PERCENT, percent));
					instrument.percent = percent;
					double balance = MyStrategy.getContext().getAccount().getBalance();
					// percent of balance used as margin, converted from account currency into the
					// instrument's base currency: quantity = margin * leverage / baseRate
					int newQuantity = (int) Math.round(balance * percent / 100.0 * leverage / baseRate);
					if (newQuantity < 1)
						newQuantity = 1;
					instrument.quantity = newQuantity;
					speak(String.format("Risk %d%%, quantity %d", percent, instrument.quantity));
				}
			}
		}
		else if (op.equals("open_orders")) {
			idx += direction;
			if (idx >= openOrders.size())
				idx = openOrders.size() -1;
			if (idx <0) 
				idx = 0;
			IOrder order = openOrders.get(idx);
			double profit = Math.round((order.getProfitLossInAccountCurrency() + 2 * order.getCommission()) * 100) / 100.0;
			speak(String.format(
					"%s %s, profit: %s, %s, %d x, %s, open price: %s, time: %s",
					order.getFillHistory().isEmpty() ? "*" : "",
					order.getLabel(),
					formatPrice(profit),
					(order.isLong()) ? "buy" : "sell",
							Math.round(order.getAmount() * 1000000),
							order.getInstrument().getName(),
							formatPrice(order.getOpenPrice(), !shift, findMyInstrument(order.getInstrument())),
							MyUtils.formatTime(order.getCreationTime())
					));

		}
		else if (op.equals("closed_orders")) {
			idx += direction;
			if (idx >= closedOrders.size())
				idx = closedOrders.size() -1;
			if (idx <0) 
				idx = 0;
			IReportPosition position = closedOrders.get(idx);
			// exchange rate to account currency
			double r = 1;
			try {
				r = MyStrategy.getContext().getUtils().getRate(
						position.getProfitLoss().getJFCurrency(),
						MyStrategy.getContext().getAccount().getAccountCurrency() 
				);
			} catch (JFException e) {
				// TODO Auto-generated catch block
				e.printStackTrace();
			}
			double profit = Math.round((position.getProfitLoss().getAmount() * r + position.getCommission().getAmount()) *100) / 100.0;
			speak(String.format(
					"%s, profit: %s, %d x, %s, open price: %s, close price: %s, closing time: %s",
					MyUtils.formatDateTimeShort(position.getOpenTime()),
					formatPrice(profit),
					Math.round(position.getAmount()),
					position.getInstrument().getName(),
					formatPrice(position.getOpenPrice(), !shift, findMyInstrument(position.getInstrument())),
					formatPrice(position.getClosePrice(), !shift, findMyInstrument(position.getInstrument())),
					MyUtils.formatTime(position.getCloseTime())
					));
		}
		else if (op.equals("days")) {
			// down steps back in time and up returns towards the latest day, as it always did. The
			// list holds trading days only, so there is nothing to step over any more - the days
			// the market was shut are simply not in it, and each one that is gets named out loud.
			int last = Math.max(0, dayBarCount() - 1);
			dayOffset = Math.max(0, Math.min(last, dayOffset - direction));
			currentDayStats = computeDayStats(dayOffset);
			speakDayStats(currentDayStats, !shift);
		}
		else if (op.equals("guarantee")) {
			// three entries, and the cursor keys hand us steps of 1, 10 or a billion
			guaranteeChoice += Integer.signum(direction);
			guaranteeChoice = Math.max(GUARANTEE_INSTANT, Math.min(GUARANTEE_REVERSE, guaranteeChoice));
			speak(guaranteeChoiceText());
		}
		else if (op.equals("messages")) {
			idx += direction;
			if (idx < 0)
				idx = 0;
			if (idx >= MyStrategy.messages.size())
				idx = MyStrategy.messages.size() -1;
			reportMessage();
		}
		else if (op.equals("open")) {
			openType = (direction == 1) ? TYPE_BUY : TYPE_SELL;
			isDirectionSelected = true;
			reportOrderRequest();
		}
		else if (op.equals("voice")) {
			Main.selectNextVoice(direction);
		}
		else if (op.equals("text_list")) {
			idx += direction;
			if (idx < 0)
				idx = 0;
			if (idx >= textList.size())
				idx = textList.size() - 1;
			if (shift && idx < textListFull.size())
				speak(textListFull.get(idx));
			else
				speak(textList.get(idx));
		}
		
	}
	private void reportInstrument() {
		speak(String.format(
				"%s (%s)",
				instruments.get(selectedInstrument).name,
				instruments.get(selectedInstrument).instrument.isTradable() ? "Tradable" : "non tradable"
				));
	}
	private void reportPrice(int type, boolean shorter, MyInstrument instrument) {
		if (MyStrategy.getContext() != null) {
			double price = getPrice(instruments.get(selectedInstrument).getInstrument(), type == TYPE_SELL);
			speak(formatPrice(price, shorter, instrument));
		}
		else {
			speak("Please wait.");
		}

	}
	private void reportSLP() {
		double slp = instruments.get(selectedInstrument).slp;
		speak(String.format("Stop loss %s%%", formatPrice(slp)));
	}
	private void reportTPP() {
		double tpp = instruments.get(selectedInstrument).tpp;
		speak(String.format("Take profit %s%%", formatPrice(tpp)));
	}
	private void reportGSP() {
		speak(String.format("Guarantee trail %s%%", formatPrice(gsp)));
	}
	private void reportRTP() {
		speak(String.format("Reverse trigger %s%%", formatPrice(rtp)));
	}
	private void reportRLP() {
		speak(String.format("Reverse lock %s%%", formatPrice(rlp)));
	}
	private void reportQuantity() {
		speak(String.format("Quantity %d", instruments.get(selectedInstrument).quantity));
	}
	// rate that turns 1 unit of the instrument's base (primary) currency into account currency - the
	// quantity key 6 computes is a base-currency amount, but the balance it is sized from is in
	// account currency, so this is what connects the two. 1 when the base currency already is the
	// account currency (a USD/JPY position on a USD account: no conversion needed at all); askPrice,
	// the instrument's own live tick, when the account currency is the quote currency (EUR/USD on a
	// USD account, where the ask price already is USD per EUR - this is the common case and must
	// come from the instrument's own tick, not a separate lookup, or it can disagree with the price
	// the rest of this class is already using for the same instrument); and, for a cross pair
	// involving neither, a rate the platform derives from other subscribed pairs. 0 if that rate
	// could not be obtained, same meaning as a missing tick elsewhere in this class: not ready yet.
	private double baseCurrencyRate(MyInstrument instrument, double askPrice) {
		ICurrency base = instrument.instrument.getPrimaryJFCurrency();
		ICurrency quote = instrument.instrument.getSecondaryJFCurrency();
		ICurrency account = MyStrategy.getContext().getAccount().getAccountCurrency();
		if (base.getCurrencyCode().equals(account.getCurrencyCode()))
			return 1;
		if (quote.getCurrencyCode().equals(account.getCurrencyCode()))
			return askPrice;
		try {
			return MyStrategy.getContext().getUtils().getRate(base, account, OfferSide.ASK);
		} catch (JFException e) {
			e.printStackTrace();
			return 0;
		}
	}
	// derives the balance-usage percent (rounded to the nearest 1%, 5 to MAX_RISK_PERCENT) that a quantity
	// corresponds to. Used to keep instrument.percent in sync whenever quantity is set some
	// other way (key 5, or the initial seed the first time key 6 is used).
	// quantity = (balance * percent/100) * leverage / baseRate, so percent is the inverse of that.
	private int computeRiskPercent(MyInstrument instrument, double baseRate, double leverage) {
		double balance = MyStrategy.getContext().getAccount().getBalance();
		if (balance <= 0 || baseRate <= 0 || leverage <= 0)
			return 5;
		double percent = instrument.quantity * baseRate / leverage / balance * 100.0;
		int rounded = (int) Math.round(percent);
		return Math.max(5, Math.min(MAX_RISK_PERCENT, rounded));
	}
	private void reportRisk() {
		MyInstrument instrument = instruments.get(selectedInstrument);
		if (instrument.percent < 0) {
			// not seeded yet: derive an initial value from the instrument's configured quantity
			if (MyStrategy.getContext() == null) {
				speak("Please wait.");
				return;
			}
			ITick tick = getLastTick(instrument.getInstrument());
			double leverage = instrument.instrument.getLeverageUse();
			if (tick == null || leverage <= 0) {
				speak("Please wait.");
				return;
			}
			double rate = baseCurrencyRate(instrument, tick.getAsk());
			if (rate <= 0) {
				speak("Please wait.");
				return;
			}
			instrument.percent = computeRiskPercent(instrument, rate, leverage);
		}
		speak(String.format("Risk %d%%, quantity %d", instrument.percent, instrument.quantity));
	}
	private void processRate() {
		rate += 20;
		if (rate > 90)
			rate = 25;
		String s = "Speech rate: Slow";
		if (rate > 40)
			s = "Speech rate: Normal";
		if (rate > 60)
			s = "Speech rate: Fast";
		if (rate > 80)
			s = "Speech rate: Faster";
		speak(s);
	}
	private void reportOrderRequest() {
		MyInstrument instrument = instruments.get(selectedInstrument);
		String direction = (openType == TYPE_BUY) ? "buy" : "sell"; 
		speak(String.format("%s, %d x %s, stop loss: %s%%, take profit: %s%%, Press space to confirm.",
				direction, 
				instrument.quantity,  instrument.name,
				formatPrice(instrument.slp), formatPrice(instrument.tpp) 
				));
	}
	private void processConfirm() {
		if (op.equals("open") ) {
			if (openType == TYPE_NONE) {
				speak("Please select buy or sell, by pressing up or down cursors.");
				return;
			}
			MyInstrument instrument = instruments.get(selectedInstrument);
			if (!instrument.instrument.isTradable()) {
				speak("non tradable");
				return;
			}
			int labelId  = getLabelId();
			// use market price if no price is set
			if (openPrice < initTick.getAsk() && openPrice > initTick.getBid())
				openPrice = 0;
			double slp = initTick.getAsk() * instrument.slp / 100.0 / instrument.instrument.getLeverageUse();
			double tpp = initTick.getAsk() * instrument.tpp / 100.0 / instrument.instrument.getLeverageUse();
			int direction;
			if (openType == TYPE_HEDGE)
				direction = Command.OPERATION_HEDGE;
			else if (openType == TYPE_BUY)
				direction = Command.OPERATION_BUY;
			else
				direction = Command.OPERATION_SELL;
			new Command(instrument.getDShortName(), direction, slp, tpp, instrument.quantity, "B" + labelId, openPrice).execute();
		}
		else if (op.equals("close_order")) {
			IOrder order = openOrders.get(idx);
			if (false && !order.getInstrument().isTradable()) {
				speak("non tradable");
				return;
			}
			MyStrategy.getContext().executeTask(new CloseOrderTask(order));
		}
		else if (op.equals("update_sl_tp")) {
			if (pendingUpdateOrder == null)
				return;
			if (updateTargetLevel == 0) {
				MyStrategy.getContext().executeTask(new UpdateOrderTask(pendingUpdateOrder));
			}
			else {
				String label = pendingUpdateOrder.getLabel();
				pendingConditionalUpdates.removeIf(p -> p.order.getLabel().equals(label));
				pendingConditionalUpdates.add(new PendingConditionalUpdate(pendingUpdateOrder, updateTargetPrice, updateTargetLevel > 0));
				speak("Will update stop loss and take profit when price reaches " + formatPrice(updateTargetPrice));
			}
		}
		else if (op.equals("guarantee")) {
			if (pendingGuaranteeOrder == null)
				return;
			if (guaranteeChoice == GUARANTEE_REVERSE) {
				String label = pendingGuaranteeOrder.getLabel();
				ReverseGuard existing = findReverseGuard(label);
				if (existing != null && !existing.hedged) {
					// removal only makes sense before the reverse position exists - once hedged, taking
					// the guard away leaves a pair of live positions with nothing watching them. Re-check
					// hedged here too: the guard could have fired between the key press and this confirm.
					reverseGuards.remove(existing);
					speak("Reverse guard removed from " + label + ".");
				}
				else if (existing != null) {
					speak(String.format(
							"Reverse guard on %s already opened its reverse position. It cannot be removed this way.",
							label));
				}
				else {
					armReverseGuard(pendingGuaranteeOrder);
				}
			}
			else {
				armProfitGuarantee(pendingGuaranteeOrder, guaranteeChoice);
			}
		}

	}
	private void reportOpenOrders() {
		if (MyStrategy.getContext() != null) {
			try {
				openOrders = MyStrategy.getContext().getEngine().getOrders();
				op = "open_orders";
				idx = openOrders .size() -1;
				speak(String.format("Open positions: %d", openOrders.size()));
			} catch (JFException e) {
				speak("Error");
			}
		}
		else
			speak("Not connected.");
	}

	private void reportClosedOrders() {
		if (MyStrategy.getContext() != null) {
			try {
				closedOrders = MyStrategy.getContext().getReportService().getClosedPositions(System.currentTimeMillis() - 14 *24*3600*1000 , System.currentTimeMillis());
				// unique values
				closedOrders = new ArrayList<>(new HashSet<>(closedOrders ));

				// sort by date
				Collections.sort(closedOrders, Comparator.comparing(IReportPosition::getOpenTime));

				op = "closed_orders";
				idx = closedOrders.size() -1;
				speak(String.format("Closed positions: %d", closedOrders.size()));
			} catch (JFException e) {
				speak("Error");
			}
		}
		else
			speak("Not connected.");
	}
	private void reportMessage() {
		if (MyStrategy.messages.size() == 0) {
			speak("No message");
			return;
		}
		IMessage message = MyStrategy.messages.get(idx);
		String label = (message.getOrder() != null) ? message.getOrder().getLabel() + "," : "";
		MyInstrument instrument = (message.getOrder() != null) ? findMyInstrument(message.getOrder().getInstrument()) : null;
		String content = (message.getContent() != null) ? message.getContent().replace("null", "") : "";
		content = formatMessageContentForSpeech(content, instrument);
		speak(String.format(
				"%d, %s: %s %s, %s",
				idx + 1,
				message.getType().name().replace('_', ' '),
				label,
				content,
						MyUtils.formatTime(message.getCreationTime())
				));
	}
	// strips the broker's order/position id numbers (not useful spoken aloud) and shortens
	// any price number to the same short format used elsewhere, whatever the message's own
	// wording is. The quantity ("0.005 mil.") is always followed by "mil." and is the only
	// other decimal number the broker's messages contain, so that suffix is what tells a
	// price apart from a quantity.
	private String formatMessageContentForSpeech(String content, MyInstrument instrument) {
		content = content.replaceAll("(?i)\\s*-?\\s*Position\\s*#\\d+", "");
		content = content.replaceAll("#\\d+\\s*", "");
		content = content.replaceAll("\\(\\s*\\)", ""); // left behind when an id was all a pair of parens held

		Matcher m = Pattern.compile("\\d+\\.\\d+(?!\\s*mil)").matcher(content);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			double price = Double.parseDouble(m.group());
			m.appendReplacement(sb, Matcher.quoteReplacement(formatPrice(price, true, instrument)));
		}
		m.appendTail(sb);
		return sb.toString();
	}
	// Account-currency value of a one point move in the instrument's price for this position.
	// Derived from the platform's own profit figure whenever the position has moved at least a pip,
	// so contract size, quote currency and the conversion rate all come from the platform instead of
	// being reconstructed here. Only a position still sitting on its open price needs the pip cost
	// API, and there the sign cannot go wrong because the move is measured in the profitable
	// direction either way.
	private double accountValuePerPricePoint(IOrder order, ITick tick) throws JFException {
		// a long is closed at the bid and a short at the ask
		double exit = order.isLong() ? tick.getBid() : tick.getAsk();
		double move = order.isLong() ? exit - order.getOpenPrice() : order.getOpenPrice() - exit;
		double pip = order.getInstrument().getPipValue();
		double profit = order.getProfitLossInAccountCurrency();
		if (Math.abs(move) >= pip && profit != 0)
			return profit / move;
		ICurrency accountCurrency = MyStrategy.getContext().getAccount().getAccountCurrency();
		double perPip = MyStrategy.getContext().getUtils().convertPipToCurrency(order.getInstrument(), accountCurrency);
		return perPip * order.getAmount() * 1000000 / pip;
	}

	// Shift+3 and Shift+4: what all open positions together would be worth if every one of them ran
	// to its stop loss, or to its take profit, set against what closing them all right now would
	// give. A position with no level on that side stays open, so it contributes what it is worth now
	// and is reported as not counted.
	private void reportPotential(boolean stopLossSide) {
		if (MyStrategy.getContext() == null) {
			speak("Not connected.");
			return;
		}
		List<IOrder> orders;
		try {
			orders = MyStrategy.getContext().getEngine().getOrders();
		} catch (JFException e) {
			e.printStackTrace();
			speak("Error");
			return;
		}

		double now = 0;
		double potential = 0;
		int counted = 0;
		int missing = 0;
		for (IOrder order : orders) {
			if (order.getState() != IOrder.State.FILLED)
				continue;
			// the same round trip estimate the open position list already speaks
			double commission = 2 * order.getCommission();
			double current = order.getProfitLossInAccountCurrency() + commission;
			now += current;

			double target = stopLossSide ? order.getStopLossPrice() : order.getTakeProfitPrice();
			ITick tick = (target > 0) ? getLastTick(order.getInstrument()) : null;
			if (tick == null) {
				missing++;
				potential += current;
				continue;
			}
			try {
				double perPoint = accountValuePerPricePoint(order, tick);
				double move = order.isLong() ? target - order.getOpenPrice() : order.getOpenPrice() - target;
				potential += perPoint * move + commission;
				counted++;
			} catch (JFException e) {
				e.printStackTrace();
				missing++;
				potential += current;
			}
		}

		if (counted == 0 && missing == 0) {
			speak("No open positions");
			return;
		}
		String tail = (missing > 0)
				? String.format(" %d without a %s.", missing, stopLossSide ? "stop loss" : "take profit")
				: "";
		speak(String.format(
				"If all %s are hit: %s. Closing now: %s. Difference: %s.%s",
				stopLossSide ? "stop losses" : "take profits",
				formatPrice(roundMoney(potential)),
				formatPrice(roundMoney(now)),
				formatPrice(roundMoney(potential - now)),
				tail
				));
	}

	private double roundMoney(double amount) {
		return Math.round(amount * 100) / 100.0;
	}

	private void reportAccount() {
		if (MyStrategy.getContext() != null) {
			String currency = MyStrategy.getContext().getAccount().getAccountCurrency().getSymbol();
			speak(String.format(
					"Account balance: %s%s, used leverage: %s%%, equity: %s%s",
					MyStrategy.getContext().getAccount().getBalance(),
					currency,
					MyStrategy.getContext().getAccount().getUseOfLeverage(),
					MyStrategy.getContext().getAccount().getEquity(),
					currency
					));
		}
		else {
			speak("Not connected");
		}
	}
	private void reportHistory(Period period) {
		if (MyStrategy.getContext() == null) {
			speak("Please wait");
			op = "";
			return;
		}
		speak("History of lows and highs, loading");
		
		List<IBar>  bars;
		try {
			IHistory history = MyStrategy.getContext().getHistory();
			Instrument x = instruments.get(selectedInstrument).getInstrument();
			long prevBarTime = history.getPreviousBarStart(period, history.getLastTick(x).getTime());
			long startTime =  history.getTimeForNBarsBack(period, prevBarTime, 100);
			//long startTime =  prevBarTime - 3*24*3600*1000;
			bars = history.getBars(x, period, OfferSide.ASK, startTime, prevBarTime);
		} catch (JFException e) {
			// TODO Auto-generated catch block
			e.printStackTrace();
			speak("Error");
			op = "";
			return;
		}
		textList.clear();
		textListFull.clear();
		for (int i = 0; i < bars.size(); i++) {
			textList.add(String.format(
					"%s: %s: till %s",
					formatPrice(bars.get(i).getLow(), true, instruments.get(selectedInstrument)),
					formatPrice(bars.get(i).getHigh(), true, instruments.get(selectedInstrument)),
					MyUtils.formatTime(bars.get(i).getTime())
					));
			textListFull.add(String.format(
					"%s: %s: till %s",
					formatPrice(bars.get(i).getLow(), false, instruments.get(selectedInstrument)),
					formatPrice(bars.get(i).getHigh(), false, instruments.get(selectedInstrument)),
					MyUtils.formatTime(bars.get(i).getTime())
					));
		}
		op = "text_list";
		idx = textList.size() - 1;
		speak("History ready");

	}

	private static class DayStats {
		String dayName;
		boolean hasData;
		double minPrice;
		long minTime;
		double maxPrice;
		long maxTime;
		long dayStart; // the daily candle's own start time, the baseline for loading intraday detail
		boolean intradayLoaded; // minTime and maxTime are filled in on demand, by left and right
	}

	// The daily candles F7 browses. One history call covers the whole range, where a day at a time
	// used to mean 288 five minute bars fetched on every arrow press. Filter.WEEKENDS asks the
	// broker to leave out the days the market never opened, so what comes back is trading days only.
	private List<IBar> getDayBars() {
		Instrument instrument = instruments.get(selectedInstrument).getInstrument();
		if (dayBars != null && instrument.equals(dayBarsInstrument))
			return dayBars;
		if (MyStrategy.getContext() == null)
			return null;
		IHistory history = MyStrategy.getContext().getHistory();
		try {
			// counting candles back from the last one sidesteps day boundaries altogether: a daily
			// candle opens at midnight UTC, which is not midnight here, and the arithmetic that
			// used to bridge the two is what made whole days go missing
			long lastBar = history.getBarStart(Period.DAILY, history.getLastTick(instrument).getTime());
			dayBars = history.getBars(instrument, Period.DAILY, OfferSide.ASK, Filter.WEEKENDS,
					MAX_DAYS_BACK, lastBar, 0);
			dayBarsInstrument = instrument;
		} catch (JFException e) {
			e.printStackTrace();
			dayBars = null;
			dayBarsInstrument = null;
		}
		return dayBars;
	}

	private int dayBarCount() {
		List<IBar> bars = getDayBars();
		return (bars == null) ? 0 : bars.size();
	}

	// names a daily candle by the day it actually covers. The candle runs from midnight UTC, so it
	// is read back in UTC too - deriving the name from the local clock instead is what let the
	// spoken date drift away from the prices being spoken with it.
	private String formatDayName(long barTime) {
		// the locale is pinned: everything else here is spoken in English, and the day and month
		// names would otherwise follow whatever regional setting the machine happens to carry
		return ZonedDateTime.ofInstant(Instant.ofEpochMilli(barTime), ZoneOffset.UTC)
				.format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.ENGLISH));
	}

	private DayStats computeDayStats(int offset) {
		DayStats stats = new DayStats();
		List<IBar> bars = getDayBars();
		if (bars == null || bars.isEmpty()) {
			stats.dayName = "No days loaded";
			stats.hasData = false;
			return stats;
		}
		// offset counts back from the latest day, which is the last candle in the list
		int index = bars.size() - 1 - offset;
		if (index < 0 || index >= bars.size()) {
			stats.dayName = "That day";
			stats.hasData = false;
			return stats;
		}
		IBar bar = bars.get(index);
		stats.dayStart = bar.getTime();
		stats.dayName = formatDayName(bar.getTime());
		stats.hasData = true;
		stats.minPrice = bar.getLow();
		stats.maxPrice = bar.getHigh();
		return stats;
	}

	// A daily candle knows what the day's low and high were, but not when they happened. Left and
	// right ask for exactly that, so the five minute bars are fetched here and only here - once for
	// each day the user actually asks about, instead of once for every day browsed past.
	private void loadIntradayTimes(DayStats stats) {
		if (stats.intradayLoaded || !stats.hasData)
			return;
		stats.intradayLoaded = true; // one attempt per day, whether or not it finds anything
		if (MyStrategy.getContext() == null)
			return; // not connected right now; the price was already announced, just without a time
		Instrument instrument = instruments.get(selectedInstrument).getInstrument();
		IHistory history = MyStrategy.getContext().getHistory();
		try {
			long from = history.getBarStart(Period.FIVE_MINS, stats.dayStart);
			// today's candle is still open, and "now" falls mid-bar; align the end to the last
			// completed 5 min bar, or getBars() rejects the interval
			long rawEnd = Math.min(stats.dayStart + 24 * 3600 * 1000L, System.currentTimeMillis());
			long to = history.getPreviousBarStart(Period.FIVE_MINS, rawEnd);
			if (to < from)
				return;
			// the same weekend filter the daily candle was built with. Without it the market breaks
			// inside the day come back as flat bars, and one of those can carry the day's own high
			// or low - which would pin the announced time to a minute nothing actually traded in.
			List<IBar> bars = history.getBars(instrument, Period.FIVE_MINS, OfferSide.ASK,
					Filter.WEEKENDS, from, to);
			if (bars.isEmpty())
				return;
			IBar minBar = bars.get(0);
			IBar maxBar = bars.get(0);
			for (IBar bar : bars) {
				if (bar.getLow() < minBar.getLow())
					minBar = bar;
				if (bar.getHigh() > maxBar.getHigh())
					maxBar = bar;
			}
			// the prices stay the daily candle's own: those are what was already announced, and
			// only the timing is being filled in here
			stats.minTime = minBar.getTime();
			stats.maxTime = maxBar.getTime();
		} catch (JFException e) {
			e.printStackTrace();
		}
	}

	private void speakDayStats(DayStats stats, boolean shorter) {
		MyInstrument mi = instruments.get(selectedInstrument);
		if (!stats.hasData) {
			speak(stats.dayName + ". No data.");
			return;
		}
		// no times here: they cost a second history call, and left and right are what ask for them
		speak(String.format(
				"%s. Min: %s. Max: %s.",
				stats.dayName,
				formatPrice(stats.minPrice, shorter, mi),
				formatPrice(stats.maxPrice, shorter, mi)
				));
	}

	private void reportDay() {
		currentDayStats = computeDayStats(dayOffset);
		speakDayStats(currentDayStats, true);
	}

	private void speakDayMin(boolean shorter) {
		if (currentDayStats == null || !currentDayStats.hasData) {
			speak("No data");
			return;
		}
		MyInstrument mi = instruments.get(selectedInstrument);
		loadIntradayTimes(currentDayStats);
		speak(String.format("Min: %s%s",
				formatPrice(currentDayStats.minPrice, shorter, mi),
				timeSuffix(currentDayStats.minTime)));
	}

	private void speakDayMax(boolean shorter) {
		if (currentDayStats == null || !currentDayStats.hasData) {
			speak("No data");
			return;
		}
		MyInstrument mi = instruments.get(selectedInstrument);
		loadIntradayTimes(currentDayStats);
		speak(String.format("Max: %s%s",
				formatPrice(currentDayStats.maxPrice, shorter, mi),
				timeSuffix(currentDayStats.maxTime)));
	}

	// " at 14:35", or nothing at all when the intraday bars could not say when it happened
	private String timeSuffix(long time) {
		return (time > 0) ? " at " + MyUtils.formatTime(time) : "";
	}

	// the long form used by F8 only: for prices above 1000 the fractional part carries no
	// useful information for a peak, so it is dropped; smaller prices (FX pairs) keep every digit.
	// F5/F6 use plain formatPrice(x, false, ...) instead - this rounding is specific to peaks.
	private String formatPeakPriceLong(double price) {
		if (price > 1000)
			return formatPrice(Math.round(price)).replaceAll("..$", "");
		return formatPrice(price);
	}
	private void reportPeaks() {
		if (MyStrategy.getContext() == null) {
			speak("Please wait");
			op = "";
			return;
		}
		speak("Peaks, loading");
		// captured now, before handing off to the background thread: selectedInstrument could change
		// while the fetch is still in flight, and the result must stay tied to the instrument it was
		// asked for
		MyStrategy.getContext().executeTask(new ReportPeaksTask(instruments.get(selectedInstrument)));
	}
	private JSONArray getJSONTicks(Instrument instrument, Long days) {
		List<ITick> ticks = loadTicks(instrument, days);

		JSONArray json = new JSONArray();
		try {
			for (int i=0; i<ticks.size(); i++) {
				ITick tick = ticks.get(i);
				JSONObject row = new JSONObject();
				row.put("time", tick.getTime());
				row.put("ask", tick.getAsk());
				row.put("bid", tick.getBid());
				json.put(row);
			}
		} catch (JSONException e) {
			e.printStackTrace();
			return null;
		}
		return json;
	}

	private JSONArray getJSONBars(Instrument instrument, Long days, Period period) {
		List<IBar> bars = loadBars(instrument, days, period);

		JSONArray json = new JSONArray();
		try {
			for (int i=0; i<bars.size(); i++) {
				IBar bar = bars.get(i);
				JSONObject row = new JSONObject();
				row.put("time", bar.getTime());
				row.put("open", bar.getOpen());
				row.put("high", bar.getHigh());
				row.put("low", bar.getLow());
				row.put("close", bar.getClose());
				row.put("volume", bar.getVolume());

				json.put(row);
			}
		} catch (JSONException e) {
			e.printStackTrace();
			return null;
		}


		return json;
	}
	public void onAPISuccess(String result) {
		JSONObject json ;
		try {
			json = new JSONObject(result);

			speak(json.getString("message"));
		} catch (JSONException e) {
			e.printStackTrace();
			speak("invalid JSON");
			return;
		}
	}
	public void onAPIError(int responseCode) {
		speak("Error " + responseCode);
	}
	private List<ITick> loadTicks(Instrument instrument, Long days) {
		TreeMap<Long, ITick> allTicks = new TreeMap<Long, ITick>();
		try {
			for (Long day = days; day >0; day--) {
				System.out.println(day);
				ITick lastTick = MyStrategy.getContext().getHistory().getLastTick(instrument);
				List<ITick> ticks = MyStrategy.getContext().getHistory().getTicks(
						instrument,
						lastTick.getTime() -day * 24*3600*1000-120000, lastTick.getTime() - (day-1) * 24*3600*1000);
				for (int i=0; i<ticks.size(); i++)
					allTicks.put(ticks.get(i).getTime(), ticks.get(i));
			}
			System.out.println(allTicks.size());
			return new ArrayList<ITick>(allTicks.values());
		}
		catch(Exception e) {
			e.printStackTrace();
			return null;
		}
	}
	private List<IBar> loadBars(Instrument instrument, Long days, Period period) {
		TreeMap<Long, IBar> allBars = new TreeMap<Long, IBar>();
		try {
			for (Long day = days; day >0; day--) {
				System.out.println(day);
				long time = System.currentTimeMillis();
				List<IBar> bars = MyStrategy.getContext().getHistory().getBars(
						instrument,
						period,OfferSide.ASK,
						time -day * 24*3600*1000-120000, time - (day-1) * 24*3600*1000);
				for (int i=0; i<bars.size(); i++)
					allBars.put(bars.get(i).getTime(), bars.get(i));
			}
			System.out.println(allBars.size());
			return new ArrayList<IBar>(allBars.values());
		}
		catch(Exception e) {
			e.printStackTrace();
			return null;
		}
	}

	private void buildModel() {
		speak("Building model in background");
		JSONObject json = new JSONObject();
		try {
			json.put("command", "build_model");
			json.put("instrument", instruments.get(selectedInstrument).dShortName);
			json.put("ticks", getJSONTicks(instruments.get(selectedInstrument).getInstrument(), 1l));
			json.put("bars", getJSONBars(instruments.get(selectedInstrument).getInstrument(), 1l, Period.ONE_HOUR));
		} catch (JSONException e1) {
			e1.printStackTrace();
			speak("Error");
			return;
		}
		new Thread(new JSONSender(this, json)).run();


	}
	private void adjustOpenPrice(int direction, boolean shorter) {

		MyInstrument instrument = instruments.get(selectedInstrument);
		double pip = instrument.instrument.getPipValue();
		openPrice = openPrice * (1 + direction * 0.0002);
		openPrice  = Math.round(openPrice  /pip)*pip;
		// remove trailing zeros which sometime apears
		openPrice   = Math.round(openPrice * 1000000) / 1000000.0;
		System.out.println(openPrice);

		String formatted = formatPrice(openPrice, shorter, instrument);
		if (openType == TYPE_HEDGE) {
			speak("Hedging at " + formatted);
		}
		else {
			speak("Target price " + formatted + ". Press up for buy, down for sell.");
		}
	}

	// rounds to at most 'digits' significant figures, e.g. (52365.21, 5) -> 52365, (6543.21, 5) -> 6543.2
	private double roundToSignificantDigits(double value, int digits) {
		if (value == 0)
			return 0;
		double d = Math.ceil(Math.log10(Math.abs(value)));
		int power = digits - (int) d;
		double magnitude = Math.pow(10, power);
		return Math.round(value * magnitude) / magnitude;
	}

	private void adjustUpdateTarget(int direction, boolean shorter) {
		updateTargetLevel += direction;
		if (updateTargetLevel == 0) {
			speak("Now");
			return;
		}
		double mid = (updateInitTick.getAsk() + updateInitTick.getBid()) / 2.0;
		double step = mid / 5000.0;
		double target;
		if (updateTargetLevel > 0)
			target = updateInitTick.getAsk() + updateTargetLevel * step;
		else
			target = updateInitTick.getBid() + updateTargetLevel * step;
		updateTargetPrice = roundToSignificantDigits(target, 5);
		MyInstrument mi = pendingUpdateOrder != null ? findMyInstrument(pendingUpdateOrder.getInstrument()) : null;
		speak("Target: " + formatPrice(updateTargetPrice, shorter, mi));
	}

	// called from MyStrategy.onTick for every tick; delegates to the singleton instance
	public static void checkConditionalUpdate(Instrument instrument, ITick tick) {
		if (instance == null)
			return;
		instance.checkPendingConditionalUpdate(instrument, tick);
		instance.checkProfitGuarantees(instrument, tick);
		instance.checkReverseGuards(instrument, tick);
	}

	private double roundToPip(double price, double pip) {
		double rounded = Math.round(price / pip) * pip;
		// remove trailing zeros which sometime apears
		return Math.round(rounded * 1000000) / 1000000.0;
	}

	// hedge size = original * (1 - triggerPercent/100 * 1.2): the wider the trigger (key 8) was
	// set, the smaller the hedge, since a wider trigger already let more of the move through
	// before the hedge opens. Floors at 0 instead of going negative for a trigger percent above
	// 1/1.2 (~83.3), and the increment rounding can still floor it to 0. Shared by the F10 menu's
	// preview text and by ReverseTask's actual order, so both always agree.
	private double computeReverseAmount(IOrder order, double triggerPercent) {
		double sizeFactor = Math.max(0, 1 - triggerPercent / 100.0 * 1.2);
		double rawReverseAmount = order.getAmount() * 1_000_000 * sizeFactor;
		return Math.round(rawReverseAmount / order.getInstrument().getTradeAmountIncrement())
				* order.getInstrument().getTradeAmountIncrement() / 1_000_000.0;
	}

	// F10's reverse guard choice: watches one position and, the first time it is more than the
	// trigger percent under water, opens the opposite position (see computeReverseAmount for its
	// size). Fires once and once
	// only - after that the guard exists just to set the surviving side's stop when the other one
	// goes. Callers are expected to have already checked for an existing guard on this order (see the
	// VK_F10 handler), since re-arming one is handled separately, by replacing it or offering to remove it.
	private void armReverseGuard(IOrder order) {
		if (MyStrategy.getContext() == null) {
			speak("Please wait");
			return;
		}
		String label = order.getLabel();
		double triggerPercent = rtp;
		double lockPercent = rlp;
		// the distance to halve later is the one the position has now, before the guard moves anything
		double stopLoss = order.getStopLossPrice();
		double stopDistance = (stopLoss > 0) ? Math.abs(order.getOpenPrice() - stopLoss) : 0;
		double threshold = order.getOpenPrice() * triggerPercent / 100.0
				/ order.getInstrument().getLeverageUse();
		reverseGuards.add(new ReverseGuard(order, threshold, stopDistance, lockPercent, triggerPercent));
		// the guard only ever fires if the position survives long enough to get there. With every
		// instrument configured at slp 5 and the trigger also at 5 percent, the two land on the same
		// price and the broker's stop wins, so this is worth saying out loud rather than leaving the
		// guard to sit there doing nothing.
		String warning = "";
		if (stopDistance <= 0)
			warning = " It has no stop loss, so nothing can be halved when one side closes later.";
		else if (stopDistance <= threshold)
			warning = " Warning: its own stop loss is at or inside the trigger, so it will close before"
					+ " the reverse position can open. Widen the stop loss first.";
		speak(String.format("Reverse guard set on %s.%s", label, warning));
	}

	// called for every tick; fires each guard once, then watches the pair
	private void checkReverseGuards(Instrument instrument, ITick tick) {
		for (ReverseGuard g : reverseGuards) {
			if (!g.original.getInstrument().equals(instrument))
				continue;
			if (g.firing)
				continue;

			if (!g.hedged) {
				IOrder.State originalState = g.original.getState();
				if (originalState == IOrder.State.CLOSED || originalState == IOrder.State.CANCELED) {
					// closed or canceled before it ever went far enough; nothing to guard
					reverseGuards.remove(g);
					continue;
				}
				if (originalState != IOrder.State.FILLED)
					continue; // still a pending conditional order; wait for it to fill before watching it
				// a long is marked against the bid and a short against the ask
				double exit = g.original.isLong() ? tick.getBid() : tick.getAsk();
				double adverse = g.original.isLong()
						? g.original.getOpenPrice() - exit
						: exit - g.original.getOpenPrice();
				if (adverse < g.threshold)
					continue;
				g.firing = true;
				MyStrategy.getContext().executeTask(new ReverseTask(g, tick));
				continue;
			}

			// submitOrder hands back a CREATED order and the fill arrives later, so the test has to be
			// "is this one gone" rather than "is this one filled" - otherwise the reverse counts as
			// closed on the very next tick and the pair is torn down as soon as it is built
			if (g.reverse.getState() == IOrder.State.CANCELED) {
				// the hedge never existed; the original keeps the levels the guard gave it
				reverseGuards.remove(g);
				speak("The reverse position against " + g.original.getLabel() + " was canceled.");
				continue;
			}
			boolean originalGone = g.original.getState() == IOrder.State.CLOSED;
			boolean reverseGone = g.reverse.getState() == IOrder.State.CLOSED;
			if (!originalGone && !reverseGone)
				continue;
			if (originalGone && reverseGone) {
				// both gone, there is no survivor to protect
				reverseGuards.remove(g);
				continue;
			}
			IOrder survivor = originalGone ? g.reverse : g.original;
			IOrder closed = originalGone ? g.original : g.reverse;
			// the price the other side actually closed at, which is what the new stop is measured from
			double base = (closed.getClosePrice() > 0)
					? closed.getClosePrice()
					: (survivor.isLong() ? tick.getBid() : tick.getAsk());
			g.firing = true;
			MyStrategy.getContext().executeTask(new ReverseAdjustTask(g, survivor, base));
		}
	}

	private String guaranteeChoiceText() {
		if (guaranteeChoice == GUARANTEE_INSTANT)
			return String.format(
					"Instant guarantee: stop loss at %s percent, following the price. Press enter to confirm.",
					formatPrice(gsp));
		if (guaranteeChoice == GUARANTEE_CONDITIONAL)
			return "Conditional guarantee: wait for the take profit price, then follow the price. Press enter to confirm.";

		ReverseGuard existing = findReverseGuard(pendingGuaranteeOrder.getLabel());
		if (existing != null && !existing.hedged)
			return "Reverse guard already set. Press enter to remove it.";
		if (existing != null)
			return "Reverse guard already opened its reverse position. It cannot be removed this way.";
		long units = Math.round(computeReverseAmount(pendingGuaranteeOrder, rtp) * 1_000_000);
		return String.format(
				"Reverse guard: if it loses %s percent, an opposite position of %d opens. Press enter to confirm.",
				formatPrice(rtp), units);
	}

	// a level 'percent' away from the current price, on the profitable or the losing side of the
	// order. Same distance convention as the rest of the class: price * percent / 100 / leverage.
	private double guaranteeLevel(IOrder order, ITick tick, double percent, boolean profitable) {
		Instrument instrument = order.getInstrument();
		double ref = order.isLong() ? tick.getAsk() : tick.getBid();
		double distance = ref * percent / 100.0 / instrument.getLeverageUse();
		double price = (order.isLong() == profitable) ? ref + distance : ref - distance;
		double pip = instrument.getPipValue();
		price = Math.round(price / pip) * pip;
		// remove trailing zeros which sometime apears
		return Math.round(price * 1000000) / 1000000.0;
	}

	// F10: puts a trailing stop on an already-open position. The instant mode starts trailing at
	// once; the conditional mode waits for the price the order's take profit was set to. Both push
	// the real take profit far out of reach, so the broker cannot close the position there and the
	// exit stays with the trailing stop.
	private void armProfitGuarantee(IOrder order, int choice) {
		if (MyStrategy.getContext() == null) {
			speak("Please wait");
			return;
		}
		String label = order.getLabel();
		double slPercent = gsp;

		// already guarded: re-arming replaces only the trailing-stop percent on the existing guard -
		// not its stop price, not its trailing/conditional state. A fresh arm from scratch would
		// hand back the ground the trailing stop already gave up.
		for (ProfitGuarantee existing : profitGuarantees) {
			if (existing.order.getLabel().equals(label)) {
				existing.slPercent = slPercent;
				speak(String.format("Guarantee on %s updated: %s percent.", label, formatPrice(slPercent)));
				return;
			}
		}

		ITick tick = getLastTick(order.getInstrument());
		if (tick == null)
			return;

		double triggerPrice = 0;
		if (choice == GUARANTEE_CONDITIONAL) {
			triggerPrice = order.getTakeProfitPrice();
			if (triggerPrice <= 0) {
				speak("No take profit set on this order. Conditional guarantee needs one.");
				return;
			}
		}

		ProfitGuarantee g = new ProfitGuarantee(order, choice == GUARANTEE_CONDITIONAL, triggerPrice, slPercent);
		profitGuarantees.add(g);

		double takeProfit = guaranteeLevel(order, tick, GUARANTEE_TP_PERCENT, true);
		if (choice == GUARANTEE_INSTANT) {
			// placed unconditionally, even when it tightens an existing stop or locks in a loss:
			// the point of the instant mode is "from here on I lose no more than slPercent percent"
			double stop = guaranteeLevel(order, tick, slPercent, false);
			g.stopPrice = stop;
			submitGuarantee(g, stop, takeProfit);
			speak(String.format("Instant guarantee on %s. Stop loss %s.", label, formatPrice(stop)));
		}
		else {
			submitGuarantee(g, Double.NaN, takeProfit);
			speak(String.format("Conditional guarantee on %s. Waiting for %s.", label, formatPrice(triggerPrice)));
		}
	}

	private void submitGuarantee(ProfitGuarantee g, double stop, double takeProfit) {
		g.inFlight = true;
		MyStrategy.getContext().executeTask(new GuaranteeTask(g, stop, takeProfit));
	}

	// called for every tick; moves each armed guarantee along
	private void checkProfitGuarantees(Instrument instrument, ITick tick) {
		for (ProfitGuarantee g : profitGuarantees) {
			if (!g.order.getInstrument().equals(instrument))
				continue;
			IOrder.State orderState = g.order.getState();
			if (orderState == IOrder.State.CLOSED || orderState == IOrder.State.CANCELED) {
				// the stop was hit, or the position was closed by hand
				profitGuarantees.remove(g);
				continue;
			}
			if (orderState != IOrder.State.FILLED)
				continue; // still a pending conditional order; nothing to trail until it fills
			if (g.inFlight || System.currentTimeMillis() < g.retryAfter)
				continue;

			if (!g.trailing) {
				// a long position exits at the bid and a short at the ask, so that is the price the
				// take profit would have been filled at
				double exit = g.order.isLong() ? tick.getBid() : tick.getAsk();
				boolean reached = g.order.isLong() ? exit >= g.triggerPrice : exit <= g.triggerPrice;
				if (!reached)
					continue;
				g.trailing = true;
				double stop = guaranteeLevel(g.order, tick, g.slPercent, false);
				double takeProfit = guaranteeLevel(g.order, tick, GUARANTEE_TP_PERCENT, true);
				g.stopPrice = stop;
				submitGuarantee(g, stop, takeProfit);
				speak(String.format("Target reached on %s. Stop loss %s.", g.order.getLabel(), formatPrice(stop)));
				continue;
			}

			double stop = guaranteeLevel(g.order, tick, g.slPercent, false);
			// the stop only ever tightens - higher for a long, lower for a short. When the price moves
			// against us the new level is worse than the one we hold, and we leave it alone. After a
			// refusal there is nothing holding at all, so retry regardless.
			boolean better = g.order.isLong() ? stop > g.stopPrice : stop < g.stopPrice;
			if (!better && !g.stopFailed)
				continue;
			g.stopPrice = stop;
			// the take profit stays out at 50 percent of the current price, not the price at arm
			// time - re-pushed with every stop move so a target moved by hand is put back too.
			double takeProfit = guaranteeLevel(g.order, tick, GUARANTEE_TP_PERCENT, true);
			submitGuarantee(g, stop, takeProfit);
		}
	}

	private void checkPendingConditionalUpdate(Instrument instrument, ITick tick) {
		Iterator<PendingConditionalUpdate> it = pendingConditionalUpdates.iterator();
		while (it.hasNext()) {
			PendingConditionalUpdate p = it.next();
			if (!p.order.getInstrument().equals(instrument))
				continue;
			boolean reached = p.above ? tick.getAsk() >= p.targetPrice : tick.getBid() <= p.targetPrice;
			if (reached) {
				it.remove();
				MyStrategy.getContext().executeTask(new UpdateOrderTask(p.order));
				speak("Target price reached. Updating stop loss and take profit.");
			}
		}
	}

}