// 8-channel BLE smart switch: ESP32-C3 + 74HC595 (Arduino-ESP32 core 4.0.0)
#include <BLE.h>
#include <Preferences.h>

const int DATA_PIN   = 4;   // 595 pin 14 (SER)
const int CLOCK_PIN  = 5;   // 595 pin 11 (SRCLK)
const int LATCH_PIN  = 6;   // 595 pin 12 (RCLK)
const bool RELAY_ACTIVE_LOW = true;  // usual for 8-channel relay modules

#define SERVICE_UUID "7b1e0001-5c3a-4f1d-9a2b-3c4d5e6f7a80"
#define SWITCH_UUID  "7b1e0002-5c3a-4f1d-9a2b-3c4d5e6f7a80"

// Push button between a GPIO and GND, with debouncing
struct Button {
  int pin;
  bool lastReading;
  bool stable;
  unsigned long changedAt;

  void begin() {
    pinMode(pin, INPUT_PULLUP);
    delay(5);
    lastReading = stable = digitalRead(pin);
  }

  bool isOn() { return stable == LOW; }   // switch closed to GND

  bool changed() {           // true once each time the switch moves
    bool reading = digitalRead(pin);
    if (reading != lastReading) {
      lastReading = reading;
      changedAt = millis();
    }
    if (millis() - changedAt > 30 && reading != stable) {
      stable = reading;
      return true;
    }
    return false;
  }

  bool pressed() {           // for push buttons: true once per press
    return changed() && isOn();
  }
};

Button button1 = { 0, HIGH, HIGH, 0 };  // GPIO0: relay 1
Button button2 = { 1, HIGH, HIGH, 0 };  // GPIO1: relay 2
Button button3 = { 3, HIGH, HIGH, 0 };  // GPIO3: relays 3 to 8

Button button4 = { 10, HIGH, HIGH, 0 }; // GPIO10: relays 3 to 8 on
Button button5 = { 7, HIGH, HIGH, 0 };  // GPIO7:  all, pairs, two pairs

struct Command { uint8_t channel; uint8_t on; };  // channel 1-8, or 0 = all

BLECharacteristic switchChar;
Preferences prefs;
QueueHandle_t commands;
uint8_t states = 0;          // bit 0 = relay 1 ... bit 7 = relay 8

void writeRegister() {
  uint8_t out = RELAY_ACTIVE_LOW ? (uint8_t)~states : states;
  digitalWrite(LATCH_PIN, LOW);
  shiftOut(DATA_PIN, CLOCK_PIN, MSBFIRST, out);
  digitalWrite(LATCH_PIN, HIGH);
}

void publish() {
  writeRegister();
  prefs.putUChar("states", states);
  switchChar.setValue(&states, 1);
  switchChar.notify();
  Serial.printf("Relay mask: 0x%02X\n", states);
}

// Cycles for relays 3 to 8 (the last entry is all off)
const uint8_t CYCLE3[] = {
  0x0C, 0x30, 0xC0,   // 3+4, 5+6, 7+8
  0x3C, 0xF0, 0xCC,   // 3-6, 5-8, 3+4+7+8
  0x00
};
const uint8_t CYCLE5[] = {
  0xFC,               // all six first
  0x0C, 0x30, 0xC0,
  0x3C, 0xF0, 0xCC,
  0x00
};

// Quick press (within 3 s of the last one): next step of the cycle.
// Later press: turn relays 3 to 8 off, or start again if they are already off.
void pressCycle(const uint8_t *cycle, int count, unsigned long &lastPress) {
  unsigned long now = millis();
  bool quick = lastPress != 0 && now - lastPress <= 3000;
  lastPress = now;

  uint8_t group = states & 0xFC;
  uint8_t next = cycle[0];
  if (!quick) {
    if (group) next = 0x00;
  } else {
    for (int i = 0; i < count; i++) {
      if (cycle[i] == group) {
        next = cycle[(i + 1) % count];
        break;
      }
    }
  }
  states = (states & 0x03) | next;      // leave relays 1 and 2 alone
}

void pressButton3() {
  static unsigned long lastPress = 0;
  pressCycle(CYCLE3, sizeof(CYCLE3), lastPress);
}

void pressButton5() {
  static unsigned long lastPress = 0;
  pressCycle(CYCLE5, sizeof(CYCLE5), lastPress);
}

void onSwitchWrite(BLECharacteristic &c, const BLEConnInfo &conn) {
  size_t len = 0;
  const uint8_t *d = c.getValue(&len);
  if (len == 2 && d[0] <= 8 && d[1] <= 1) {
    Command cmd = { d[0], d[1] };
    xQueueSend(commands, &cmd, 0);
  }
  // A write replaces the stored value, so put the real state back
  c.setValue(&states, 1);
}

void setup() {
  Serial.begin(115200);

  pinMode(DATA_PIN, OUTPUT);
  pinMode(CLOCK_PIN, OUTPUT);
  pinMode(LATCH_PIN, OUTPUT);
  button1.begin();
  button2.begin();
  pinMode(button3.pin, INPUT_PULLUP);
  button4.begin();
  pinMode(button5.pin, INPUT_PULLUP);

  prefs.begin("switch", false);
  states = prefs.getUChar("states", 0);

  // Latching switches: match their position at power-up
  if (button1.isOn()) states |= 0x01; else states &= ~0x01;
  if (button2.isOn()) states |= 0x02; else states &= ~0x02;
  if (button4.isOn()) states |= 0xFC;
  writeRegister();

  commands = xQueueCreate(16, sizeof(Command));

  BLE.begin("C3-Switch");
  BLEServer server = BLE.createServer();
  server.onDisconnect([](BLEServer s, const BLEConnInfo &conn, uint8_t reason) {
    BLE.startAdvertising();
  });

  BLEService service = server.createService(BLEUUID(SERVICE_UUID));
  switchChar = service.createCharacteristic(
      BLEUUID(SWITCH_UUID),
      BLEProperty::Read | BLEProperty::Write | BLEProperty::Notify,
      BLEPermission::ReadWriteOpen);
  switchChar.onWrite(onSwitchWrite);
  switchChar.setValue(&states, 1);
  server.start();

  BLEAdvertising adv = BLE.getAdvertising();
  adv.addServiceUUID(BLEUUID(SERVICE_UUID));
  adv.setScanResponse(true);
  adv.start();
}

void loop() {
  Command cmd;
  while (xQueueReceive(commands, &cmd, 0) == pdTRUE) {
    if (cmd.channel == 0)   states = cmd.on ? 0xFF : 0x00;
    else if (cmd.on)        states |=  (1 << (cmd.channel - 1));
    else                    states &= ~(1 << (cmd.channel - 1));
    publish();
  }

  if (button1.changed()) {
    if (button1.isOn()) states |= 0x01; else states &= ~0x01;
    publish();
  }
  if (button2.changed()) {
    if (button2.isOn()) states |= 0x02; else states &= ~0x02;
    publish();
  }
  if (button3.pressed()) { pressButton3(); publish(); }
  if (button4.changed()) {
    if (button4.isOn()) states |= 0xFC; else states &= ~0xFC;
    publish();
  }
  if (button5.pressed()) { pressButton5();  publish(); }
  delay(5);
}
