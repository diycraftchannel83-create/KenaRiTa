const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_kenari_uid";
const BOB_UID = "bob_kenari_uid";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function validBirdPayload(uid, extra = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    ringId: "KTS-101",
    name: "Golden Voice",
    sex: "Jantan",
    breed: "Yorkshire / lokal",
    colorMutation: "Yellow Intensive",
    origin: "Kenari Tasikmalaya",
    notes: "Sehat dan gacor",
    category: "INDUKAN",
    cage: "A1",
    clientCreatedAt: Date.now() - 5000,
    createdAt: now,
    updatedAt: now,
    ...extra,
  };
}

function validAlarmPayload(uid, extra = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    eggDate: Date.now() - 86400000,
    fatherRingId: "KTS-001",
    motherRingId: "KTS-002",
    note: "Telur 4 butir",
    clientCreatedAt: Date.now() - 5000,
    createdAt: now,
    updatedAt: now,
    ...extra,
  };
}

test("Unauthenticated user cannot read or write birds or breedingAlarms", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("birds").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("birds")
      .doc("KTS-101")
      .set(validBirdPayload(ALICE_UID))
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("breedingAlarms")
      .get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("breedingAlarms")
      .doc("alarm_1")
      .set(validAlarmPayload(ALICE_UID))
  );
});

test("Authenticated owner can create, read, list, update, and delete birds", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const birdsCol = aliceDb.collection("users").doc(ALICE_UID).collection("birds");

  // Create
  await assertSucceeds(birdsCol.doc("KTS-101").set(validBirdPayload(ALICE_UID)));

  // List & Get
  await assertSucceeds(birdsCol.get());
  await assertSucceeds(birdsCol.doc("KTS-101").get());

  // Partial Update preserving immutable createdAt & userId
  await assertSucceeds(
    birdsCol.doc("KTS-101").update({
      name: "Golden Voice Pro",
      cage: "B2",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject immutable createdAt modification
  await assertFails(
    birdsCol.doc("KTS-101").update({
      createdAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject ghost field injection
  await assertFails(
    birdsCol.doc("KTS-102").set(validBirdPayload(ALICE_UID, { ringId: "KTS-102", isAdmin: true }))
  );

  // Reject @DocumentId id field inside payload
  await assertFails(
    birdsCol.doc("KTS-103").set(validBirdPayload(ALICE_UID, { id: "KTS-103", ringId: "KTS-103" }))
  );

  // Reject future timestamp
  await assertFails(
    birdsCol.doc("KTS-104").set(
      validBirdPayload(ALICE_UID, {
        ringId: "KTS-104",
        createdAt: new Date(Date.now() + 60000),
        updatedAt: new Date(Date.now() + 60000),
      })
    )
  );

  // Delete
  await assertSucceeds(birdsCol.doc("KTS-101").delete());
});

test("Authenticated owner can create, list, update, and delete breedingAlarms", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const alarmsCol = aliceDb.collection("users").doc(ALICE_UID).collection("breedingAlarms");

  await assertSucceeds(alarmsCol.doc("alarm_1").set(validAlarmPayload(ALICE_UID)));
  await assertSucceeds(alarmsCol.get());
  await assertSucceeds(
    alarmsCol.doc("alarm_1").update({
      note: "Telur menetas 3 ekor",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertSucceeds(alarmsCol.doc("alarm_1").delete());
});

test("Cross-user isolation: Bob cannot read or write Alice's birds or alarms", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.firestore();
    await db
      .collection("users")
      .doc(ALICE_UID)
      .collection("birds")
      .doc("KTS-101")
      .set(validBirdPayload(ALICE_UID));
    await db
      .collection("users")
      .doc(ALICE_UID)
      .collection("breedingAlarms")
      .doc("alarm_1")
      .set(validAlarmPayload(ALICE_UID));
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("birds").get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("birds")
      .doc("KTS-101")
      .update({ name: "Hacked" })
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("breedingAlarms")
      .doc("alarm_1")
      .delete()
  );
});
