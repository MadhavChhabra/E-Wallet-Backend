# Deployment

How I put the backend on a server. It runs MySQL, the app and Caddy (for https) with Docker Compose.

This is for an AWS EC2 `t3.micro` with Ubuntu, but any Linux server with Docker works. AWS is only free for the first 6 months, after that it's about $13 a month, so set a budget alert first.

## 1. Server

- Create the instance and allow ports 22 (only your IP), 80 and 443
- Give it an Elastic IP so the address doesn't change
- Make a free domain on [DuckDNS](https://www.duckdns.org) and point it to that IP

Then install Docker and add some swap, 1 GB of memory is not enough on its own:

```bash
sudo apt-get update && sudo apt-get install -y docker.io docker-compose-v2
sudo usermod -aG docker $USER && newgrp docker
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile
sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
```

## 2. Start it

```bash
git clone https://github.com/MadhavChhabra/E-Wallet-Backend.git
cd E-Wallet-Backend/deploy
cp .env.example .env    # fill in your values
docker compose up -d
```

The image comes from GitHub Packages, so the package has to be public (GitHub > Packages > e-wallet-backend > Package settings).

Check it with `curl https://your-domain/actuator/health`

## 3. Updates

Run the Deploy workflow in GitHub Actions to build a new image. The server picks it up by itself if you add this to `crontab -e`:

```
*/5 * * * * cd ~/E-Wallet-Backend/deploy && docker compose pull -q app && docker compose up -d app
```

## 4. Other settings

- Build the app with `--dart-define=API_BASE_URL=https://your-domain`
- `CORS_ORIGINS` in `.env` has to match the website address
- In the Razorpay dashboard add a webhook to `https://your-domain/api/v1/payments/razorpay/webhook` for `payment.captured`
- For password reset emails set the `MAIL_` values, then look for "Mail is ready" in `docker compose logs app`
