# E-Wallet Backend

This is the API for my digital wallet app. You can add money, send it to people, link bank accounts and save cards.

Try it here: https://madhavchhabra.github.io/E-Wallet-Frontend/ (tap "Just looking? Try the demo", no sign up needed). Razorpay is in test mode so no real money moves.

The Flutter app is in [E-Wallet-Frontend](https://github.com/MadhavChhabra/E-Wallet-Frontend).

## Built with

Java 17, Spring Boot 3.2, MySQL, JWT for login, Razorpay for payments. It runs in Docker on an AWS EC2 server.

## How it handles money

- A transfer either fully happens or doesn't happen at all.
- Accounts are always locked in the same order, so two people paying each other at the same time don't get stuck waiting on each other.
- Payments can be retried safely. Send the same `Idempotency-Key` and you only get charged once.
- Razorpay payments are checked on the server. There's also a webhook, so your money still gets added if the app closes halfway.
- Every night a job adds up all the transactions and logs an error if a balance doesn't match.
- Deleting an account removes your personal details but keeps the payments, since the other person still needs their history.

## Run it

You need Java 17 and MySQL 8.

1. Create the database: `CREATE DATABASE ewallet_new;`
2. Copy `application-local.properties.example` to `application-local.properties` (both in `src/main/resources`) and put your MySQL login in it
3. Start it: `./mvnw spring-boot:run`

It starts on http://localhost:8080 and creates the tables by itself. All the endpoints are listed at http://localhost:8080/swagger-ui.html

For tests run `./mvnw test`. They use an in-memory database so you don't need MySQL for them.

## Settings

It runs without any of these. Set them as environment variables when you need them.

| Variable | For |
|---|---|
| `RAZORPAY_ENABLED`, `RAZORPAY_KEY_ID`, `RAZORPAY_KEY_SECRET`, `RAZORPAY_WEBHOOK_SECRET` | Adding money |
| `GOOGLE_OAUTH_ENABLED`, `GOOGLE_CLIENT_ID` | Google sign in |
| `MAIL_ENABLED`, `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD` | Emailing password reset codes |
| `APP_STORAGE_TYPE=s3`, `APP_STORAGE_S3_BUCKET`, `APP_STORAGE_S3_REGION` | Keeping photos in S3 instead of on disk |
| `APP_CORS_ALLOWED_ORIGINS` | Websites that can call the API |
| `DEMO_ENABLED` | The demo account button, on by default |

To put it on a server see [DEPLOYMENT.md](DEPLOYMENT.md).
