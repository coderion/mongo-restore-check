// Deterministic, fictional sample data for the mongo-restore-check example backup.
const shop = db.getSiblingDB('shop');
const day = (n) => new Date(Date.UTC(2026, 0, 1) + n * 86400000);
shop.customers.insertMany(
  Array.from({ length: 50 }, (_, i) => ({ _id: i + 1, email: `customer${i + 1}@example.com`, createdAt: day(i) })));
shop.orders.insertMany(
  Array.from({ length: 500 }, (_, i) => ({ _id: i + 1, customerId: (i % 50) + 1, total: (i % 97) + 0.5, createdAt: day(i % 360) })));
shop.customers.createIndex({ email: 1 }, { unique: true, name: 'customers_email' });
shop.orders.createIndex({ customerId: 1 }, { name: 'orders_customer' });
shop.createView('big_orders', 'orders', [{ $match: { total: { $gt: 90 } } }]);
