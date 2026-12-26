// 8-channel BLE smart switch: ESP32-C3 + 74HC595 (Arduino-ESP32 core 3.x)
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLE2902.h>
#include <Preferences.h>

const int DATA_PIN   = 4;   // 595 pin 14 (SER)
const int CLOCK_PIN  = 5;   // 595 pin 11 (SRCLK)
const int LATCH_PIN  = 6;   // 595 pin 12 (RCLK)
const int OE_PIN     = 7;   // 595 pin 13 (OE, active low)
const int BUTTON_PIN = 10;  // "all off" button to GND
const bool RELAY_ACTIVE_LOW = true;  // usual for 8-channel relay modules

#define SERVICE_UUID "7b1e0001-5c3a-4f1d-9a2b-3c4d5e6f7a80"
#define SWITCH_UUID  "7b1e0002-5c3a-4f1d-9a2b-3c4d5e6f7a80"

struct Command { uint8_t channel; uint8_t on; };  // channel 1-8, or 0 = all

BLECharacteristic *switchChar;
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
  switchChar->setValue(&states, 1);
  switchChar->notify();
  Serial.printf("Relay mask: 0x%02X\n", states);
}

class SwitchCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *c) override {
    if (c->getLength() == 2) {
      uint8_t *d = c->getData();
      if (d[0] <= 8 && d[1] <= 1) {
        Command cmd = { d[0], d[1] };
        xQueueSend(commands, &cmd, 0);
      }
    }
    // A write replaces the stored value, so put the real state back
    c->setValue(&states, 1);
  }
};

class ServerCallbacks : public BLEServerCallbacks {
  void onDisconnect(BLEServer *s) override {
    BLEDevice::startAdvertising();
  }
};

void setup() {
  Serial.begin(115200);

  // Keep the 595 outputs disabled until it holds valid data
  digitalWrite(OE_PIN, HIGH);
  pinMode(OE_PIN, OUTPUT);
  pinMode(DATA_PIN, OUTPUT);
  pinMode(CLOCK_PIN, OUTPUT);
  pinMode(LATCH_PIN, OUTPUT);
  pinMode(BUTTON_PIN, INPUT_PULLUP);

  prefs.begin("switch", false);
  states = prefs.getUChar("states", 0);
  writeRegister();
  digitalWrite(OE_PIN, LOW);

  commands = xQueueCreate(16, sizeof(Command));

  BLEDevice::init("C3-Switch");
  BLEServer *server = BLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());

  BLEService *service = server->createService(SERVICE_UUID);
  switchChar = service->createCharacteristic(
      SWITCH_UUID,
      BLECharacteristic::PROPERTY_READ |
      BLECharacteristic::PROPERTY_WRITE |
      BLECharacteristic::PROPERTY_NOTIFY);
  switchChar->addDescriptor(new BLE2902());
  switchChar->setCallbacks(new SwitchCallbacks());
  switchChar->setValue(&states, 1);
  service->start();

  BLEAdvertising *adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SERVICE_UUID);
  adv->setScanResponse(true);
  BLEDevice::startAdvertising();
}

void loop() {
  Command cmd;
  while (xQueueReceive(commands, &cmd, 0) == pdTRUE) {
    if (cmd.channel == 0)   states = cmd.on ? 0xFF : 0x00;
    else if (cmd.on)        states |=  (1 << (cmd.channel - 1));
    else                    states &= ~(1 << (cmd.channel - 1));
    publish();
  }

  // Debounced "all off" button
  static bool lastReading = HIGH, stable = HIGH;
  static unsigned long changedAt = 0;
  bool reading = digitalRead(BUTTON_PIN);
  if (reading != lastReading) {
    lastReading = reading;
    changedAt = millis();
  }
  if (millis() - changedAt > 30 && reading != stable) {
    stable = reading;
    if (stable == LOW) {
      states = 0;
      publish();
    }
  }
  delay(5);
}
