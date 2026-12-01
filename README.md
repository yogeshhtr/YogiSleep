# Yogi Sleep

A sleep tracker for Android that learns your sleep from **how you use your phone**. There's nothing to wear and no cloud. The app has **no internet permission**, so no data can leave the phone.

Big text, night-blue high-contrast colours, and plain-English explanations make it easy for elders to read.

**Download:** the latest `YogiSleep.apk` is on the [Releases](../../releases) page. Every push to `main` builds a new one.

## What it shows

- **Last night:**
  - A sleep score from 0 to 100.
  - When you fell asleep and woke up.
  - How long you slept, and how often you woke.
  - A timeline of the night: blue is asleep and orange is phone use.
  - How certain the model is.
  - A plain-English "why this score".
- **Is this right?** Confirm the night, or enter the real times. Each answer retrains your personal model on the phone.
- **Trends (week / month):**
  - Hours slept per night, against your goal.
  - Your usual bedtime and wake time.
  - Regularity.
  - Sleep debt.
  - Social jet lag (free days vs work days; you choose your free days).
  - A forecast for tonight.
- **Insights:** unusual nights, the effect of late phone use, and weekday vs free-day patterns.
- **Notifications:**
  - A wind-down reminder before your learned bedtime.
  - A morning summary.
  - A late-night phone-use alert.
  - Weekly insights on Sunday.
  - An optional **smart wake alarm**.
- **Export** of all nights as a CSV file.

## How it works

1. **Signals.** Android's Usage Access gives the app the times the screen was turned on and off and when the phone was unlocked. Android keeps these for only a few days, so Yogi Sleep copies them to its own private file at every check. At each check it also records:
   - whether the phone is charging;
   - optionally, a 3-second motion sample showing how still the phone is.

   These checks run every 30 minutes, from 19:00 to 13:00.
2. **Per-minute features.** Each night is studied from 18:00 to 14:00. That window is 1,200 minutes, and each minute gets these features:
   - how much the phone was really in use (a glance at a notification without unlocking counts only a little);
   - whether it was unlocked;
   - whether it was charging;
   - how still it was.
3. **Hidden Markov model.** A two-state model (awake / asleep) runs per minute:
   - The chance of falling asleep or waking up changes with the time of day. It follows a **circadian prior learned from your own nights**: 96 slots of 15 minutes.
   - **Viterbi decoding** finds the most likely sleep path.
   - The **forward-backward** algorithm gives a probability of being asleep for every minute. These probabilities are the certainty shown in the app.
4. **Episode.** Asleep blocks separated by short wakes are joined into the main sleep. Awake runs inside it count as interruptions.
5. **Learning on the phone.**
   - Each night slowly adjusts the model's emission probabilities and your circadian prior. This is unsupervised, with expected counts similar to Baum-Welch.
   - Nights you confirm or correct count much more strongly. They are labelled data.
6. **Analytics:**
   - Circular statistics for times around midnight.
   - Robust z-scores (median / MAD) to flag unusual nights.
   - Trend smoothing for the forecast.
   - Social jet lag after Roenneberg: the mid-sleep on free days minus the mid-sleep on work days.

The approach follows published research on phone-based sleep sensing:
- Cuttone et al. 2017, *SensibleSleep*, PLOS ONE;
- Abdullah et al. 2014, *Towards circadian computing*, UbiComp;
- Ciman & Wac 2019, *iSenseSleep*, JMIR mHealth;
- Min et al. 2014, *Toss 'N' Turn*, CHI;
- Wittmann et al. 2006, *Social jetlag*;
- Phillips et al. 2017, *Sleep Regularity Index*.

The sleep engine is plain Kotlin with unit tests on synthetic nights. The tests run in CI on every build.

## Limits (please read)

- The app measures **when you are off your phone**, not your brain or body. Studies of this method report errors of roughly **20 to 50 minutes** for bedtime, wake time and duration. It cannot measure sleep stages.
- If you leave the phone untouched while awake (TV, chatting, the phone in another room), it may think you fell asleep early. If you lie awake without the phone, that counts as asleep. Correcting a few nights helps it learn your habits.
- If you check the phone before you are fully awake, or not until long after waking, the wake time will be off by that much.
- **Smart wake** can only sense your movement if the phone lies on the bed. Otherwise it simply rings at your wake time.
- The **first week** uses population averages (asleep about 23:30 to 06:30) until it has learned you.
- On **Android 6 to 8** the system shows only app switches, not screen on and off, so results there are rougher.
- Some phones (Xiaomi, Samsung, Oppo, Vivo, Huawei) stop background apps. If the app says "Background checks are being stopped", allow Yogi Sleep to run in the background in battery settings, or open it once a day.
- This is not a medical device. If you have trouble sleeping, see a doctor.

## Permissions

- **Usage access:** to read screen on/off and unlock times. You grant this in Settings.
- **Notifications:** for the reminders and the summary.
- **Exact alarm:** only for the smart wake alarm.
- **Full-screen alarm:** to show the wake-up page over the lock screen.
- **Start at boot:** to re-arm reminders after a restart.

## Build

The app is Kotlin with views built in code. It needs minSdk 23 and targets SDK 34. The release build is minified and shrunk. GitHub Actions runs the unit tests, builds the signed release APK, and publishes it as release `vN`.
