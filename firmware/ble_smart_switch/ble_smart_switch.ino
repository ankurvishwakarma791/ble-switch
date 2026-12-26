/*
  8-channel BLE smart switch
  ESP32-C3 + 74HC595, ESP32 core 4.0.0

  Switch 1  GPIO0   latching   relay 1 on/off
  Switch 2  GPIO1   latching   relay 2 on/off
  Button 3  GPIO3   push       cycles relays 3-8
  Switch 4  GPIO10  latching   relays 3-8 on/off
  Button 5  GPIO20  push       cycles relays 3-8, starting with all on
*/
#include <BLE.h>
#include <Preferences.h>

// ---------- Settings ----------
const int DATA_PIN  = 4;                  // 595 pin 14
const int CLOCK_PIN = 5;                  // 595 pin 11
const int LATCH_PIN = 6;                  // 595 pin 12
const int OE_PIN    = 7;                  // 595 pin 13, LOW = outputs on
const bool RELAY_ACTIVE_LOW = true;

const unsigned int  BIT_DELAY_US     = 10;    // larger = slower 595 transfer
const unsigned long DEBOUNCE_MS    = 50;
const unsigned long QUICK_PRESS_MS = 3000;
const unsigned long REFRESH_MS     = 100;   // rewrite the 595 this often

const char *DEVICE_NAME  = "C3-Switch";
const char *SERVICE_UUID = "7b1e0001-5c3a-4f1d-9a2b-3c4d5e6f7a80";
const char *SWITCH_UUID  = "7b1e0002-5c3a-4f1d-9a2b-3c4d5e6f7a80";

// ---------- Relay masks (bit 0 = relay 1) ----------
const uint8_t RELAY_1       = 0x01;
const uint8_t RELAY_2       = 0x02;
const uint8_t RELAYS_3_TO_8 = 0xFC;
const uint8_t ALL_RELAYS    = 0xFF;

// Steps for the two push buttons (0x00 = all off)
const uint8_t CYCLE_3[] = { 0x0C, 0x30, 0xC0, 0x3C, 0xF0, 0xCC, 0x00 };
const uint8_t CYCLE_5[] = { 0xFC, 0x0C, 0x30, 0xC0, 0x3C, 0xF0, 0xCC, 0x00 };

// ---------- Types ----------
struct Input {                            // switch or button wired to GND
  int pin;
  bool lastReading = HIGH;
  bool stable = HIGH;
  unsigned long changedAt = 0;

  Input(int gpio) : pin(gpio) {}

  void begin() {
    pinMode(pin, INPUT_PULLUP);
    delay(5);
    lastReading = stable = digitalRead(pin);
  }

  bool isClosed() const { return stable == LOW; }

  bool changed() {                        // true once per debounced change
    bool reading = digitalRead(pin);
    if (reading != lastReading) {
      lastReading = reading;
      changedAt = millis();
    }
    if (reading == stable || millis() - changedAt <= DEBOUNCE_MS) return false;
    stable = reading;
    return true;
  }

  bool pressed() { return changed() && isClosed(); }
};

struct Command {                          // received from the phone
  uint8_t channel;                        // 1-8, or 0 for all
  uint8_t on;                             // 0 or 1
};

// ---------- State ----------
Input switch1(0), switch2(1), button3(3), switch4(10), button5(20);
unsigned long lastPress3 = 0;
unsigned long lastPress5 = 0;

uint8_t relays = 0;
Preferences prefs;
BLECharacteristic switchChar;
QueueHandle_t commands;

// ---------- Relays ----------
void setRelays(uint8_t mask, bool on) {
  if (on) relays |= mask;
  else    relays &= ~mask;
}

// Send one byte to the 595, most significant bit first, at a slow speed
void sendByte(uint8_t value) {
  for (int bit = 7; bit >= 0; bit--) {
    digitalWrite(DATA_PIN, (value >> bit) & 1);
    delayMicroseconds(BIT_DELAY_US);      // let the data settle
    digitalWrite(CLOCK_PIN, HIGH);
    delayMicroseconds(BIT_DELAY_US);
    digitalWrite(CLOCK_PIN, LOW);
    delayMicroseconds(BIT_DELAY_US);
  }
}

void writeRelays() {
  uint8_t output = RELAY_ACTIVE_LOW ? (uint8_t)~relays : relays;
  digitalWrite(LATCH_PIN, LOW);
  sendByte(output);
  delayMicroseconds(BIT_DELAY_US);
  digitalWrite(LATCH_PIN, HIGH);          // outputs change here
  delayMicroseconds(BIT_DELAY_US);
  digitalWrite(LATCH_PIN, LOW);
}

// Drive the relays, save the state and tell the phone
void update() {
  writeRelays();
  prefs.putUChar("states", relays);
  switchChar.setValue(&relays, 1);
  switchChar.notify();
  Serial.printf("Relays: 0x%02X\n", relays);
}

// ---------- Push button cycles ----------
// Quick press: go to the next step.
// Slow press: turn relays 3-8 off, or start the cycle if already off.
void runCycle(const uint8_t *steps, int count, unsigned long &lastPress) {
  unsigned long now = millis();
  bool quick = lastPress != 0 && now - lastPress <= QUICK_PRESS_MS;
  lastPress = now;

  uint8_t current = relays & RELAYS_3_TO_8;
  uint8_t next = steps[0];

  if (quick) {
    for (int i = 0; i < count; i++) {
      if (steps[i] == current) {
        next = steps[(i + 1) % count];
        break;
      }
    }
  } else if (current != 0) {
    next = 0;
  }

  setRelays(RELAYS_3_TO_8, false);
  setRelays(next, true);
}

// ---------- Inputs ----------
void readInputs() {
  if (switch1.changed()) {
    setRelays(RELAY_1, switch1.isClosed());
    update();
  }
  if (switch2.changed()) {
    setRelays(RELAY_2, switch2.isClosed());
    update();
  }
  if (switch4.changed()) {
    setRelays(RELAYS_3_TO_8, switch4.isClosed());
    update();
  }
  if (button3.pressed()) {
    runCycle(CYCLE_3, sizeof(CYCLE_3), lastPress3);
    update();
  }
  if (button5.pressed()) {
    runCycle(CYCLE_5, sizeof(CYCLE_5), lastPress5);
    update();
  }
}

// ---------- Bluetooth ----------
void onPhoneWrite(BLECharacteristic &c, const BLEConnInfo &conn) {
  size_t length = 0;
  const uint8_t *data = c.getValue(&length);

  if (length == 2 && data[0] <= 8 && data[1] <= 1) {
    Command command = { data[0], data[1] };
    xQueueSend(commands, &command, 0);    // handled in loop()
  }
  c.setValue(&relays, 1);                 // keep reads showing the real state
}

void readPhoneCommands() {
  Command command;
  while (xQueueReceive(commands, &command, 0) == pdTRUE) {
    uint8_t mask = command.channel == 0 ? ALL_RELAYS : 1 << (command.channel - 1);
    setRelays(mask, command.on);
    update();
  }
}

void startBluetooth() {
  BLE.begin(DEVICE_NAME);

  BLEServer server = BLE.createServer();
  server.onDisconnect([](BLEServer s, const BLEConnInfo &conn, uint8_t reason) {
    BLE.startAdvertising();
  });

  BLEService service = server.createService(BLEUUID(SERVICE_UUID));
  switchChar = service.createCharacteristic(
      BLEUUID(SWITCH_UUID),
      BLEProperty::Read | BLEProperty::Write | BLEProperty::Notify,
      BLEPermission::ReadWriteOpen);
  switchChar.onWrite(onPhoneWrite);
  switchChar.setValue(&relays, 1);
  server.start();

  BLEAdvertising advertising = BLE.getAdvertising();
  advertising.addServiceUUID(BLEUUID(SERVICE_UUID));
  advertising.setScanResponse(true);
  advertising.start();
}

// ---------- Main ----------
void setup() {
  Serial.begin(115200);

  // Keep the relays off until the 595 holds valid data
  digitalWrite(OE_PIN, HIGH);
  pinMode(OE_PIN, OUTPUT);

  pinMode(DATA_PIN, OUTPUT);
  pinMode(CLOCK_PIN, OUTPUT);
  pinMode(LATCH_PIN, OUTPUT);

  switch1.begin();
  switch2.begin();
  button3.begin();
  switch4.begin();
  button5.begin();

  // Restore the saved state, then match the latching switches
  prefs.begin("switch", false);
  relays = prefs.getUChar("states", 0);
  setRelays(RELAY_1, switch1.isClosed());
  setRelays(RELAY_2, switch2.isClosed());
  if (switch4.isClosed()) setRelays(RELAYS_3_TO_8, true);
  writeRelays();
  digitalWrite(OE_PIN, LOW);              // now enable the outputs

  commands = xQueueCreate(16, sizeof(Command));
  startBluetooth();
}

void loop() {
  readPhoneCommands();
  readInputs();

  // Correct the 595 if electrical noise has changed its outputs
  static unsigned long lastRefresh = 0;
  if (millis() - lastRefresh >= REFRESH_MS) {
    lastRefresh = millis();
    writeRelays();
  }
  delay(5);
}
